package com.auraid.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.withLock
import kotlin.math.sqrt

/**
 * Manages universal .facepack (SQLite) libraries, lock-free in-memory L2 cosine search,
 * Keystore-encrypted gateway API key storage, and hardened transactional .facepatch updates.
 */
class FacePackStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("auraid_prefs", Context.MODE_PRIVATE)
    private val packsDir = File(context.filesDir, "facepacks").apply { mkdirs() }
    private val ioLock = ReentrantLock()

    private class LoadedIndex(
        val meta: PackMeta,
        val entities: Map<String, FaceEntity>,
        val entityList: List<FaceEntity>,
        val vectors: FloatArray,      // contiguous count * dim (unit normalized)
        val vectorEntityIds: Array<String>,
        val dim: Int,
        val loadVersion: Long
    )

    @Volatile
    private var currentIndex: LoadedIndex? = null

    private val loadCounter = AtomicLong(0L)

    fun activeMeta(): PackMeta? = currentIndex?.meta

    fun indexVersion(): Long = currentIndex?.loadVersion ?: 0L

    fun allEntities(): List<FaceEntity> = currentIndex?.entityList ?: emptyList()

    fun getEntity(entityId: String): FaceEntity? = currentIndex?.entities?.get(entityId)

    var similarityThreshold: Float
        get() = prefs.getFloat(KEY_THRESHOLD, 0.48f)
        set(value) {
            prefs.edit().putFloat(KEY_THRESHOLD, value.coerceIn(0.30f, 0.75f)).apply()
        }

    var otaManifestUrl: String
        get() = prefs.getString(KEY_OTA_URL, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_OTA_URL, value.trim()).apply()
        }

    var workerBaseUrl: String
        get() = prefs.getString(KEY_WORKER_URL, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_WORKER_URL, value.trim().trimEnd('/')).apply()
        }

    /**
     * Encrypted at rest via Android Keystore AES/GCM/NoPadding.
     * Transparently migrates any legacy plaintext preference on first read.
     */
    var workerApiKey: String
        get() {
            val enc = prefs.getString(KEY_WORKER_KEY_ENC, null)
            if (!enc.isNullOrBlank()) {
                return decryptKeystore(enc) ?: ""
            }
            val legacy = prefs.getString(KEY_WORKER_KEY, "") ?: ""
            if (legacy.isNotBlank()) {
                val migrated = encryptKeystore(legacy)
                if (migrated != null) {
                    prefs.edit()
                        .putString(KEY_WORKER_KEY_ENC, migrated)
                        .remove(KEY_WORKER_KEY)
                        .apply()
                }
            }
            return legacy
        }
        set(value) {
            val clean = value.trim()
            if (clean.isEmpty()) {
                prefs.edit().remove(KEY_WORKER_KEY_ENC).remove(KEY_WORKER_KEY).apply()
                return
            }
            val enc = encryptKeystore(clean)
            if (enc != null) {
                prefs.edit()
                    .putString(KEY_WORKER_KEY_ENC, enc)
                    .remove(KEY_WORKER_KEY)
                    .apply()
            } else {
                prefs.edit().putString(KEY_WORKER_KEY, clean).apply()
            }
        }

    var autoActionEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_ACTION, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_ACTION, value).apply()
        }

    var autoSyncIntervalHours: Int
        get() = prefs.getInt(KEY_AUTO_SYNC_HOURS, 6)
        set(value) {
            prefs.edit().putInt(KEY_AUTO_SYNC_HOURS, value).apply()
        }

    var lastSyncTimestampMs: Long
        get() = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_SYNC_MS, value).apply()
        }

    var showDiagnostics: Boolean
        get() = prefs.getBoolean(KEY_DIAG, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DIAG, value).apply()
        }

    /**
     * Face linger duration after disappearing from frame:
     * 0 = off, 3/5/10 = seconds, -1 = keep card & recent bar pinned until dismissed.
     */
    var faceHoldSeconds: Int
        get() = prefs.getInt(KEY_FACE_HOLD_SEC, 5)
        set(value) {
            prefs.edit().putInt(KEY_FACE_HOLD_SEC, value).apply()
        }

    fun initialize(): PackMeta? = ioLock.withLock {
        val activeId = prefs.getString(KEY_ACTIVE_PACK_ID, null)
        val installed = listInstalledPacksLocked()
        val target = installed.firstOrNull { it.packId == activeId } ?: installed.firstOrNull()
        return if (target != null) {
            activatePackLocked(target.packId)
        } else {
            currentIndex = null
            null
        }
    }

    fun listInstalledPacks(): List<PackMeta> = ioLock.withLock {
        listInstalledPacksLocked()
    }

    private fun listInstalledPacksLocked(): List<PackMeta> {
        val files = packsDir.listFiles { f -> f.isFile && f.name.endsWith(".facepack") } ?: return emptyList()
        return files.mapNotNull { file ->
            runCatching { readPackMeta(file) }.getOrNull()
        }.sortedByDescending { it.builtAt }
    }

    fun activatePack(packId: String): PackMeta = ioLock.withLock {
        activatePackLocked(packId)
    }

    private fun activatePackLocked(packId: String): PackMeta {
        val file = packFileFor(packId)
        require(file.isFile) { "未找到特征库: $packId" }
        val loaded = loadPackIntoMemory(file)
        currentIndex = loaded
        prefs.edit().putString(KEY_ACTIVE_PACK_ID, packId).apply()
        return loaded.meta
    }

    fun deletePack(packId: String): PackMeta? = ioLock.withLock {
        val file = packFileFor(packId)
        SQLiteDatabase.deleteDatabase(file)
        if (file.exists()) file.delete()
        if (currentIndex?.meta?.packId == packId) {
            currentIndex = null
            prefs.edit().remove(KEY_ACTIVE_PACK_ID).apply()
            val remaining = listInstalledPacksLocked()
            for (cand in remaining) {
                val loaded = runCatching { activatePackLocked(cand.packId) }.getOrNull()
                if (loaded != null) return loaded
            }
            return null
        }
        return currentIndex?.meta
    }

    /**
     * Auto-detects .facepack (SQLite) vs .facepatch (plain or gzipped JSON) from any content Uri
     * using bounded streaming to prevent OOM DoS. Rejects file:// URIs inside app dataDir.
     */
    fun importFromUri(uri: Uri): ImportOutcome = ioLock.withLock {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path ?: throw IllegalArgumentException("无效文件路径")
            val canon = File(path).canonicalPath
            val dataCanon = context.applicationInfo.dataDir?.let { File(it).canonicalPath }
            if (dataCanon != null && (canon == dataCanon || canon.startsWith("$dataCanon/"))) {
                throw SecurityException("安全策略：禁止从应用私有目录导入文件")
            }
        }
        val tmp = File(packsDir, "uri_import_${System.nanoTime()}.tmp")
        try {
            val total = context.contentResolver.openInputStream(uri)?.use { inp ->
                streamToFileBounded(inp, tmp, MAX_PACK_BYTES)
            } ?: throw IllegalArgumentException("无法读取所选文件")
            require(total >= 16L) { "文件内容过短，不是有效的特征库或补丁文件" }

            val header = ByteArray(16)
            tmp.inputStream().use { it.read(header) }
            if (isSqliteHeader(header)) {
                val meta = importFacePackFileLocked(tmp, expectedPackId = null, expectedRevision = null)
                ImportOutcome(
                    kind = "facepack",
                    message = "已导入「${meta.packName}」v${meta.revision}（${meta.entityCount} 人 / ${meta.embeddingCount} 条特征）",
                    packMeta = meta
                )
            } else {
                require(total <= MAX_PATCH_BYTES) { "补丁文件超过安全大小上限" }
                val rawBytes = tmp.readBytes()
                val (meta, summary) = applyPatchBytesLocked(rawBytes)
                ImportOutcome(
                    kind = "facepatch",
                    message = summary,
                    packMeta = meta
                )
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun importFacePackFile(
        sourceFile: File,
        expectedPackId: String? = null,
        expectedRevision: Int? = null
    ): PackMeta = ioLock.withLock {
        importFacePackFileLocked(sourceFile, expectedPackId, expectedRevision)
    }

    private fun importFacePackFileLocked(
        sourceFile: File,
        expectedPackId: String?,
        expectedRevision: Int?
    ): PackMeta {
        require(sourceFile.isFile && sourceFile.length() in 16L..MAX_PACK_BYTES) {
            "无效的特征库文件大小"
        }
        val header = ByteArray(16)
        sourceFile.inputStream().use { it.read(header) }
        require(isSqliteHeader(header)) { "文件不是有效的 SQLite .facepack 特征库" }

        val staged = File(packsDir, "stage_${System.nanoTime()}.tmp")
        try {
            sourceFile.copyTo(staged, overwrite = true)
            validateSqliteStructure(staged)
            val meta = readPackMeta(staged)
            validatePackId(meta.packId)
            validateModelCompatibility(meta.modelId)
            require(meta.embeddingDim == EXPECTED_DIM) {
                "不支持的特征维度: ${meta.embeddingDim}（仅支持 $EXPECTED_DIM）"
            }
            if (expectedPackId != null) {
                require(meta.packId == expectedPackId) {
                    "特征库 pack_id 不匹配：期望 $expectedPackId，实际 ${meta.packId}"
                }
            }
            if (expectedRevision != null) {
                require(meta.revision == expectedRevision) {
                    "特征库版本号不匹配：期望 v$expectedRevision，实际 v${meta.revision}"
                }
            }

            val dest = packFileFor(meta.packId)
            // Remove stale WAL/SHM/journal sidecar files before atomic rename
            cleanupSidecarFiles(dest)
            if (!staged.renameTo(dest)) {
                staged.copyTo(dest, overwrite = true)
                staged.delete()
            }
            return activatePackLocked(meta.packId)
        } catch (e: Exception) {
            if (staged.exists()) staged.delete()
            throw e
        }
    }

    fun applyPatchBytes(rawBytes: ByteArray): Pair<PackMeta, String> = ioLock.withLock {
        applyPatchBytesLocked(rawBytes)
    }

    private fun applyPatchBytesLocked(rawBytes: ByteArray): Pair<PackMeta, String> {
        require(rawBytes.size <= MAX_PATCH_BYTES) { "补丁文件超过安全大小上限" }
        val jsonBytes = if (rawBytes.size >= 2 && rawBytes[0] == 0x1f.toByte() && rawBytes[1] == 0x8b.toByte()) {
            GZIPInputStream(rawBytes.inputStream()).use { readBoundedBytes(it, MAX_PATCH_BYTES) }
        } else {
            rawBytes
        }
        val patch = try {
            JSONObject(String(jsonBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw IllegalArgumentException("无法解析文件：既不是 .facepack 数据库，也不是有效的 .facepatch 补丁")
        }

        val format = patch.optString("format")
        require(format == "facepatch/1") { "不支持的补丁格式: $format" }

        val packId = patch.getString("pack_id").trim()
        validatePackId(packId)
        val modelId = patch.getString("model_id")
        validateModelCompatibility(modelId)

        val fromRev = patch.getInt("from_revision")
        val toRev = patch.getInt("to_revision")
        require(toRev > fromRev) { "无效的补丁版本跨度: v$fromRev → v$toRev" }

        val packFile = packFileFor(packId)
        require(packFile.isFile) { "本机尚未导入基础特征库 ($packId)，请先导入完整 .facepack" }

        // Apply patch onto a staged copy first so partial failures never corrupt the live DB
        val staged = File(packsDir, "patch_stage_${System.nanoTime()}.tmp")
        packFile.copyTo(staged, overwrite = true)
        validateSqliteStructure(staged)

        var upsertedEntities = 0
        var deletedEntities = 0
        var upsertedEmbeddings = 0
        var deletedEmbeddings = 0

        try {
            val db = SQLiteDatabase.openDatabase(staged.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
            try {
                db.execSQL("PRAGMA foreign_keys=ON")
                val curMeta = readMetaMap(db)
                val localRev = curMeta["revision"]?.toIntOrNull() ?: 0
                require(localRev == fromRev) {
                    "版本不匹配：本地为 v$localRev，补丁要求基线版本 v$fromRev"
                }
                val dim = curMeta["embedding_dim"]?.toIntOrNull() ?: EXPECTED_DIM
                require(dim == EXPECTED_DIM) { "本地库维度异常: $dim" }
                val expectedVecBytes = dim * 4

                db.beginTransaction()
                try {
                    val delEnts = patch.optJSONArray("delete_entity_ids")
                    if (delEnts != null) {
                        for (i in 0 until delEnts.length()) {
                            val eid = delEnts.getString(i)
                            deletedEntities += db.delete("entities", "entity_id = ?", arrayOf(eid))
                        }
                    }

                    val delEmbs = patch.optJSONArray("delete_embedding_ids")
                    if (delEmbs != null) {
                        for (i in 0 until delEmbs.length()) {
                            val embId = delEmbs.getString(i)
                            deletedEmbeddings += db.delete("embeddings", "embedding_id = ?", arrayOf(embId))
                        }
                    }

                    val upEnts = patch.optJSONArray("upsert_entities")
                    if (upEnts != null) {
                        for (i in 0 until upEnts.length()) {
                            val e = upEnts.getJSONObject(i)
                            val avatarB64 = e.optString("avatar_webp_b64").takeIf { it.isNotBlank() && it != "null" }
                            val avatarBytes = avatarB64?.let { Base64.decode(it, Base64.DEFAULT) }
                            val cv = ContentValues().apply {
                                put("entity_id", e.getString("entity_id"))
                                put("display_name", e.getString("display_name"))
                                put("subtitle", e.optString("subtitle").takeIf { it.isNotBlank() && it != "null" })
                                put("status_text", e.optString("status_text").takeIf { it.isNotBlank() && it != "null" })
                                put("fields_json", e.getString("fields_json"))
                                if (avatarBytes != null) put("avatar_webp", avatarBytes) else putNull("avatar_webp")
                                put("content_hash", e.getString("content_hash"))
                                put("updated_at", e.optString("updated_at").takeIf { it.isNotBlank() && it != "null" })
                            }
                            db.insertWithOnConflict("entities", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                            upsertedEntities++
                        }
                    }

                    val upEmbs = patch.optJSONArray("upsert_embeddings")
                    if (upEmbs != null) {
                        for (i in 0 until upEmbs.length()) {
                            val em = upEmbs.getJSONObject(i)
                            val vecBytes = Base64.decode(em.getString("vector_f32_b64"), Base64.DEFAULT)
                            require(vecBytes.size == expectedVecBytes && isValidFiniteVector(vecBytes, dim)) {
                                "补丁包含损坏或非有限的特征向量: ${em.optString("embedding_id")}"
                            }
                            val cv = ContentValues().apply {
                                put("embedding_id", em.getString("embedding_id"))
                                put("entity_id", em.getString("entity_id"))
                                put("vector", vecBytes)
                                put("quality", em.getDouble("quality"))
                                put("source_hash", em.getString("source_hash"))
                                put("created_at", em.optString("created_at").takeIf { it.isNotBlank() && it != "null" })
                            }
                            db.insertWithOnConflict("embeddings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                            upsertedEmbeddings++
                        }
                    }

                    val metaUpdates = patch.optJSONObject("meta_updates")
                    if (metaUpdates != null) {
                        val keys = metaUpdates.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            if (k in IMMUTABLE_META_KEYS) continue
                            val cv = ContentValues().apply {
                                put("key", k)
                                put("value", metaUpdates.optString(k))
                            }
                            db.insertWithOnConflict("pack_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        }
                    }
                    // Always enforce revision == toRev
                    val revCv = ContentValues().apply {
                        put("key", "revision")
                        put("value", toRev.toString())
                    }
                    db.insertWithOnConflict("pack_meta", null, revCv, SQLiteDatabase.CONFLICT_REPLACE)

                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } finally {
                db.close()
            }

            cleanupSidecarFiles(packFile)
            if (!staged.renameTo(packFile)) {
                staged.copyTo(packFile, overwrite = true)
                staged.delete()
            }
        } catch (e: Exception) {
            SQLiteDatabase.deleteDatabase(staged)
            if (staged.exists()) staged.delete()
            throw e
        }

        val reloaded = activatePackLocked(packId)
        val summary = "增量更新成功 v$fromRev → v$toRev（更新 $upsertedEntities 人，移除 $deletedEntities 人，特征 +$upsertedEmbeddings / -$deletedEmbeddings）"
        return reloaded to summary
    }

    /**
     * Lock-free 1:N cosine search over unit-normalized 512-d float32 matrix.
     * Returns (matchOrNull, bestRawCosine) so diagnostics mode can display live scores even below threshold.
     */
    fun searchWithScore(rawQuery: FloatArray, threshold: Float = similarityThreshold): Pair<MatchResult?, Float> {
        val idx = currentIndex ?: return null to 0f
        val dim = idx.dim
        if (rawQuery.size != dim || idx.vectorEntityIds.isEmpty()) return null to 0f

        var normSq = 0.0
        for (i in 0 until dim) {
            val v = rawQuery[i]
            if (!v.isFinite()) return null to 0f
            normSq += v.toDouble() * v.toDouble()
        }
        if (!normSq.isFinite() || normSq <= 1e-12) return null to 0f
        val invNorm = (1.0 / sqrt(normSq)).toFloat()
        val query = FloatArray(dim) { i -> rawQuery[i] * invNorm }

        val mat = idx.vectors
        val count = idx.vectorEntityIds.size
        var bestScore = -2.0f
        var bestIndex = -1

        var offset = 0
        for (row in 0 until count) {
            var dot = 0.0f
            for (c in 0 until dim) {
                dot += mat[offset + c] * query[c]
            }
            if (dot.isFinite() && dot > bestScore) {
                bestScore = dot
                bestIndex = row
            }
            offset += dim
        }

        if (bestIndex < 0) return null to 0f
        if (bestScore < threshold) return null to bestScore
        val entity = idx.entities[idx.vectorEntityIds[bestIndex]] ?: return null to bestScore
        val pct = cosineToDisplayPercentage(bestScore, threshold)
        return MatchResult(entity = entity, cosine = bestScore, confidencePct = pct) to bestScore
    }

    fun search(rawQuery: FloatArray, threshold: Float = similarityThreshold): MatchResult? {
        return searchWithScore(rawQuery, threshold).first
    }

    private fun cosineToDisplayPercentage(cosine: Float, threshold: Float): Float {
        val normalized = ((cosine - threshold) / (0.82f - threshold).coerceAtLeast(0.15f)).coerceIn(0f, 1f)
        return (78f + normalized * 21.5f).coerceIn(50f, 99.9f)
    }

    private fun validateSqliteStructure(file: File) {
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val foundTables = HashSet<String>()
            db.rawQuery("SELECT type, name FROM sqlite_master", null).use { cur ->
                while (cur.moveToNext()) {
                    val type = cur.getString(0)?.lowercase() ?: continue
                    val name = cur.getString(1) ?: continue
                    if (type == "trigger" || type == "view") {
                        throw SecurityException("安全策略：拒绝包含 SQLite trigger/view 的特征库")
                    }
                    if (type == "table") {
                        foundTables.add(name)
                    }
                }
            }
            require("pack_meta" in foundTables && "entities" in foundTables && "embeddings" in foundTables) {
                "无效特征库：缺少必需数据表"
            }
        } finally {
            db.close()
        }
    }

    private fun loadPackIntoMemory(file: File): LoadedIndex {
        validateSqliteStructure(file)
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val metaMap = readMetaMap(db)
            val dim = metaMap["embedding_dim"]?.toIntOrNull() ?: EXPECTED_DIM
            require(dim == EXPECTED_DIM) { "不支持的特征维度: $dim" }

            val entitiesMap = LinkedHashMap<String, FaceEntity>()
            db.rawQuery(
                "SELECT entity_id, display_name, subtitle, status_text, fields_json, avatar_webp, updated_at FROM entities ORDER BY display_name COLLATE NOCASE",
                null
            ).use { cur ->
                while (cur.moveToNext()) {
                    if (entitiesMap.size >= MAX_ENTITIES) break
                    val eid = cur.getString(0)?.takeIf { it.isNotBlank() } ?: continue
                    val displayName = cur.getString(1)?.takeIf { it.isNotBlank() } ?: eid
                    val subtitle = cur.getString(2)
                    val statusText = cur.getString(3)
                    val fieldsJson = cur.getString(4) ?: "{}"
                    val avatarBytes = cur.getBlob(5)
                    val updatedAt = cur.getString(6)

                    val fields = parseFieldsMap(fieldsJson)
                    entitiesMap[eid] = FaceEntity(
                        entityId = eid,
                        displayName = displayName,
                        subtitle = subtitle,
                        statusText = statusText,
                        fields = fields,
                        avatarBytes = avatarBytes,
                        updatedAt = updatedAt
                    )
                }
            }

            val embIds = ArrayList<String>()
            val embBlobs = ArrayList<ByteArray>()
            val expectedBytes = dim * 4
            db.rawQuery("SELECT entity_id, vector FROM embeddings", null).use { cur ->
                while (cur.moveToNext()) {
                    if (embBlobs.size >= MAX_EMBEDDINGS) break
                    val eid = cur.getString(0) ?: continue
                    val blob = cur.getBlob(1) ?: continue
                    if (blob.size == expectedBytes && entitiesMap.containsKey(eid) && isValidFiniteVector(blob, dim)) {
                        embIds.add(eid)
                        embBlobs.add(blob)
                    }
                }
            }

            val flatVectors = FloatArray(embBlobs.size * dim)
            for (i in embBlobs.indices) {
                val bb = ByteBuffer.wrap(embBlobs[i]).order(ByteOrder.LITTLE_ENDIAN)
                val base = i * dim
                var normSq = 0.0
                for (c in 0 until dim) {
                    val v = bb.float
                    flatVectors[base + c] = v
                    normSq += v.toDouble() * v.toDouble()
                }
                if (normSq > 1e-12 && normSq.isFinite()) {
                    val inv = (1.0 / sqrt(normSq)).toFloat()
                    for (c in 0 until dim) {
                        flatVectors[base + c] *= inv
                    }
                }
            }

            val meta = buildPackMeta(metaMap, file, entitiesMap.size, embBlobs.size)
            val version = loadCounter.incrementAndGet()
            return LoadedIndex(
                meta = meta,
                entities = entitiesMap,
                entityList = entitiesMap.values.toList(),
                vectors = flatVectors,
                vectorEntityIds = embIds.toTypedArray(),
                dim = dim,
                loadVersion = version
            )
        } finally {
            db.close()
        }
    }

    private fun isValidFiniteVector(blob: ByteArray, dim: Int): Boolean {
        if (blob.size != dim * 4) return false
        val bb = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        var normSq = 0.0
        for (c in 0 until dim) {
            val v = bb.float
            if (!v.isFinite()) return false
            normSq += v.toDouble() * v.toDouble()
        }
        return normSq.isFinite() && normSq > 1e-12
    }

    private fun readPackMeta(file: File): PackMeta {
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val metaMap = readMetaMap(db)
            val entityCount = queryCount(db, "entities")
            val embCount = queryCount(db, "embeddings")
            return buildPackMeta(metaMap, file, entityCount, embCount)
        } finally {
            db.close()
        }
    }

    private fun buildPackMeta(
        metaMap: Map<String, String>,
        file: File,
        entityCount: Int,
        embCount: Int
    ): PackMeta {
        val packId = metaMap["pack_id"]?.trim()?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("无效特征库：缺少 pack_id")
        return PackMeta(
            packId = packId,
            packName = metaMap["pack_name"] ?: packId,
            description = metaMap["description"] ?: "",
            revision = metaMap["revision"]?.toIntOrNull() ?: 1,
            modelId = metaMap["model_id"] ?: "inspireface:Pikachu:4.0",
            embeddingDim = metaMap["embedding_dim"]?.toIntOrNull() ?: EXPECTED_DIM,
            recommendedThreshold = metaMap["recommended_threshold"]?.toFloatOrNull() ?: 0.48f,
            builtAt = metaMap["built_at"] ?: "",
            entityCount = entityCount,
            embeddingCount = embCount,
            filePath = file.absolutePath,
            fileSizeBytes = file.length(),
            schemaDef = SchemaDef.parse(metaMap["schema_def"])
        )
    }

    private fun readMetaMap(db: SQLiteDatabase): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        db.rawQuery("SELECT key, value FROM pack_meta", null).use { cur ->
            while (cur.moveToNext()) {
                val k = cur.getString(0) ?: continue
                val v = cur.getString(1) ?: ""
                map[k] = v
            }
        }
        return map
    }

    private fun queryCount(db: SQLiteDatabase, table: String): Int {
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { cur ->
            return if (cur.moveToFirst()) cur.getInt(0) else 0
        }
    }

    private fun parseFieldsMap(jsonStr: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        runCatching {
            val obj = JSONObject(jsonStr)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k)
                if (v.isNotBlank() && v != "null") out[k] = v
            }
        }
        return out
    }

    private fun validatePackId(packId: String) {
        require(PACK_ID_RE.matches(packId) && !packId.contains("..")) {
            "无效的 pack_id: $packId"
        }
    }

    private fun validateModelCompatibility(modelId: String) {
        require(modelId.startsWith("inspireface:Pikachu", ignoreCase = true)) {
            "模型不兼容：该特征库使用 $modelId，当前 App 引擎为 inspireface:Pikachu:4.0"
        }
    }

    private fun packFileFor(packId: String): File {
        validatePackId(packId)
        val file = File(packsDir, "$packId.facepack")
        require(file.canonicalFile.parentFile == packsDir.canonicalFile) {
            "非法特征库路径"
        }
        return file
    }

    private fun cleanupSidecarFiles(dbFile: File) {
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val sc = File(dbFile.absolutePath + suffix)
            if (sc.exists()) sc.delete()
        }
    }

    private fun isSqliteHeader(bytes: ByteArray): Boolean {
        val header = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        if (bytes.size < header.size) return false
        for (i in header.indices) {
            if (bytes[i] != header[i]) return false
        }
        return true
    }

    private fun streamToFileBounded(input: InputStream, dest: File, maxBytes: Long): Long {
        var total = 0L
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(16384)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("文件体积超过安全上限 (${maxBytes / (1024 * 1024)} MB)")
                }
                out.write(buf, 0, n)
            }
        }
        return total
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val buf = ByteArrayOutputStream()
        val chunk = ByteArray(16384)
        var total = 0
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException("解压后内容超过安全上限 (${maxBytes / (1024 * 1024)} MB)")
            }
            buf.write(chunk, 0, n)
        }
        return buf.toByteArray()
    }

    // ---------------- Android Keystore AES-GCM secret protection ----------------

    private fun getOrCreateKeystoreSecretKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey) ?: run {
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            kg.init(spec)
            kg.generateKey()
        }
    }.getOrNull()

    private fun encryptKeystore(plain: String): String? = runCatching {
        val key = getOrCreateKeystoreSecretKey() ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(1 + iv.size + ct.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(ct, 0, packed, 1 + iv.size, ct.size)
        Base64.encodeToString(packed, Base64.NO_WRAP)
    }.getOrNull()

    private fun decryptKeystore(encoded: String): String? = runCatching {
        val key = getOrCreateKeystoreSecretKey() ?: return null
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        if (packed.size < 14) return null
        val ivLen = packed[0].toInt() and 0xFF
        if (ivLen < 12 || 1 + ivLen >= packed.size) return null
        val iv = packed.copyOfRange(1, 1 + ivLen)
        val ct = packed.copyOfRange(1 + ivLen, packed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "auraid_gateway_key_v1"
        private const val EXPECTED_DIM = 512
        private const val MAX_PACK_BYTES = 150L * 1024L * 1024L
        private const val MAX_PATCH_BYTES = 32 * 1024 * 1024
        private const val MAX_ENTITIES = 50_000
        private const val MAX_EMBEDDINGS = 100_000
        private val PACK_ID_RE = Regex("^[a-zA-Z0-9._-]{1,64}$")
        private val IMMUTABLE_META_KEYS = setOf("pack_id", "model_id", "embedding_dim")

        private const val KEY_ACTIVE_PACK_ID = "active_pack_id"
        private const val KEY_THRESHOLD = "similarity_threshold"
        private const val KEY_OTA_URL = "ota_manifest_url"
        private const val KEY_WORKER_URL = "worker_base_url"
        private const val KEY_WORKER_KEY = "worker_api_key"
        private const val KEY_WORKER_KEY_ENC = "worker_api_key_enc"
        private const val KEY_AUTO_ACTION = "auto_action_enabled"
        private const val KEY_AUTO_SYNC_HOURS = "auto_sync_interval_hours"
        private const val KEY_LAST_SYNC_MS = "last_sync_timestamp_ms"
        private const val KEY_DIAG = "show_diagnostics"
        private const val KEY_FACE_HOLD_SEC = "face_hold_seconds"
    }
}
