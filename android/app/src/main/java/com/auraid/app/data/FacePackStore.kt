package com.auraid.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import kotlin.math.sqrt

/**
 * Manages universal .facepack (SQLite) libraries, lock-free in-memory L2 cosine search,
 * and transactional .facepatch differential updates.
 */
class FacePackStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("auraid_prefs", Context.MODE_PRIVATE)
    private val packsDir = File(context.filesDir, "facepacks").apply { mkdirs() }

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

    @Volatile
    private var loadCounter: Long = 0L

    fun activeMeta(): PackMeta? = currentIndex?.meta

    fun indexVersion(): Long = currentIndex?.loadVersion ?: 0L

    fun allEntities(): List<FaceEntity> = currentIndex?.entityList ?: emptyList()

    fun getEntity(entityId: String): FaceEntity? = currentIndex?.entities?.get(entityId)

    /** The user's own setting once they have moved the slider, otherwise what the active pack recommends. */
    var similarityThreshold: Float
        get() = prefs.getFloat(KEY_THRESHOLD, currentIndex?.meta?.recommendedThreshold ?: DEFAULT_THRESHOLD)
        set(value) {
            prefs.edit().putFloat(KEY_THRESHOLD, value.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)).apply()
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

    var workerApiKey: String
        get() = prefs.getString(KEY_WORKER_KEY, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_WORKER_KEY, value.trim()).apply()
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

    fun initialize(): PackMeta? {
        val activeId = prefs.getString(KEY_ACTIVE_PACK_ID, null)
        val installed = listInstalledPacks()
        val target = installed.firstOrNull { it.packId == activeId } ?: installed.firstOrNull()
        return if (target != null) {
            activatePack(target.packId)
        } else {
            currentIndex = null
            null
        }
    }

    fun listInstalledPacks(): List<PackMeta> {
        val files = packsDir.listFiles { f -> f.isFile && f.name.endsWith(".facepack") } ?: return emptyList()
        return files.mapNotNull { file ->
            runCatching { readPackMeta(file) }.getOrNull()
        }.sortedByDescending { it.builtAt }
    }

    fun activatePack(packId: String): PackMeta {
        val file = packFileFor(packId)
        require(file.isFile) { "未找到特征库: $packId" }
        val loaded = loadPackIntoMemory(file)
        currentIndex = loaded
        prefs.edit().putString(KEY_ACTIVE_PACK_ID, packId).apply()
        return loaded.meta
    }

    fun deletePack(packId: String): PackMeta? {
        val file = packFileFor(packId)
        if (file.exists()) file.delete()
        if (currentIndex?.meta?.packId == packId) {
            currentIndex = null
            prefs.edit().remove(KEY_ACTIVE_PACK_ID).apply()
            return initialize()
        }
        return currentIndex?.meta
    }

    /**
     * Auto-detects .facepack (SQLite) vs .facepatch (plain or gzipped JSON) from any content Uri.
     */
    fun importFromUri(uri: Uri): ImportOutcome {
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { readAllBytes(it) }
            ?: throw IllegalArgumentException("无法读取所选文件")
        return importFromBytes(rawBytes)
    }

    fun importFromBytes(rawBytes: ByteArray): ImportOutcome {
        require(rawBytes.size >= 16) { "文件内容过短，不是有效的特征库或补丁文件" }
        return if (isSqliteHeader(rawBytes)) {
            val meta = importFacePackBytes(rawBytes)
            ImportOutcome(
                kind = "facepack",
                message = "已导入「${meta.packName}」v${meta.revision}（${meta.entityCount} 人 / ${meta.embeddingCount} 条特征）",
                packMeta = meta
            )
        } else {
            val (meta, summary) = applyPatchBytes(rawBytes)
            ImportOutcome(
                kind = "facepatch",
                message = summary,
                packMeta = meta
            )
        }
    }

    fun importFacePackBytes(rawBytes: ByteArray): PackMeta {
        val tmp = File(packsDir, "import_${System.currentTimeMillis()}.tmp")
        try {
            tmp.writeBytes(rawBytes)
            val meta = readPackMeta(tmp)
            validateModelCompatibility(meta.modelId)
            val dest = packFileFor(meta.packId)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            return activatePack(meta.packId)
        } catch (e: Exception) {
            if (tmp.exists()) tmp.delete()
            throw e
        }
    }

    fun applyPatchBytes(rawBytes: ByteArray): Pair<PackMeta, String> {
        val jsonBytes = if (rawBytes.size >= 2 && rawBytes[0] == 0x1f.toByte() && rawBytes[1] == 0x8b.toByte()) {
            GZIPInputStream(rawBytes.inputStream()).use { readAllBytes(it) }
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

        val packId = patch.getString("pack_id")
        val modelId = patch.getString("model_id")
        validateModelCompatibility(modelId)

        val fromRev = patch.getInt("from_revision")
        val toRev = patch.getInt("to_revision")

        val packFile = packFileFor(packId)
        require(packFile.isFile) { "本机尚未导入基础特征库 ($packId)，请先导入完整 .facepack" }

        val db = SQLiteDatabase.openDatabase(packFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        var upsertedEntities = 0
        var deletedEntities = 0
        var upsertedEmbeddings = 0
        var deletedEmbeddings = 0

        try {
            db.execSQL("PRAGMA foreign_keys=ON")
            val curMeta = readMetaMap(db)
            val localRev = curMeta["revision"]?.toIntOrNull() ?: 0
            require(localRev == fromRev) {
                "版本不匹配：本地为 v$localRev，补丁要求基线版本 v$fromRev"
            }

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
                        val eid = e.getString("entity_id")
                        val avatarB64 = e.optString("avatar_webp_b64").takeIf { it.isNotBlank() && it != "null" }
                        val avatarBytes = avatarB64?.let { Base64.decode(it, Base64.DEFAULT) }
                        val cv = ContentValues().apply {
                            put("entity_id", eid)
                            put("display_name", e.getString("display_name"))
                            put("subtitle", e.optString("subtitle").takeIf { it.isNotBlank() && it != "null" })
                            put("status_text", e.optString("status_text").takeIf { it.isNotBlank() && it != "null" })
                            put("fields_json", e.getString("fields_json"))
                            if (avatarBytes != null) put("avatar_webp", avatarBytes) else putNull("avatar_webp")
                            put("content_hash", e.getString("content_hash"))
                            put("updated_at", e.optString("updated_at").takeIf { it.isNotBlank() && it != "null" })
                        }
                        // Update in place. CONFLICT_REPLACE deletes the old row first, and ON DELETE CASCADE then
                        // drops the person's vectors, which the patch only resends when the photo changed.
                        if (db.update("entities", cv, "entity_id = ?", arrayOf(eid)) == 0) {
                            db.insertOrThrow("entities", null, cv)
                        }
                        upsertedEntities++
                    }
                }

                val upEmbs = patch.optJSONArray("upsert_embeddings")
                if (upEmbs != null) {
                    for (i in 0 until upEmbs.length()) {
                        val em = upEmbs.getJSONObject(i)
                        val vecBytes = Base64.decode(em.getString("vector_f32_b64"), Base64.DEFAULT)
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
                        val cv = ContentValues().apply {
                            put("key", k)
                            put("value", metaUpdates.optString(k))
                        }
                        db.insertWithOnConflict("pack_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }

                // Roll back rather than report success with people missing; OTA then falls back to the full pack.
                val expectedVectors = metaUpdates?.optString("embedding_count")?.toIntOrNull()
                val actualVectors = queryCount(db, "embeddings")
                require(expectedVectors == null || actualVectors == expectedVectors) {
                    "补丁合入后特征数量不符（应有 $expectedVectors 条，实际 $actualVectors 条），请重新导入完整特征库"
                }

                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            db.close()
        }

        val reloaded = activatePack(packId)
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

        var normSq = 0.0f
        for (i in 0 until dim) {
            val v = rawQuery[i]
            normSq += v * v
        }
        if (normSq <= 1e-12f) return null to 0f
        val invNorm = 1.0f / sqrt(normSq)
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
            if (dot > bestScore) {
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
        // Maps [threshold .. 0.82] smoothly into [78% .. 99.5%] for intuitive human reading
        val normalized = ((cosine - threshold) / (0.82f - threshold).coerceAtLeast(0.15f)).coerceIn(0f, 1f)
        return (78f + normalized * 21.5f).coerceIn(50f, 99.9f)
    }

    private fun loadPackIntoMemory(file: File): LoadedIndex {
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val metaMap = readMetaMap(db)
            val dim = metaMap["embedding_dim"]?.toIntOrNull() ?: 512

            val entitiesMap = LinkedHashMap<String, FaceEntity>()
            db.rawQuery(
                "SELECT entity_id, display_name, subtitle, status_text, fields_json, avatar_webp, updated_at FROM entities ORDER BY display_name COLLATE NOCASE",
                null
            ).use { cur ->
                while (cur.moveToNext()) {
                    val eid = cur.getString(0)
                    val displayName = cur.getString(1)
                    val subtitle = cur.getString(2)
                    val statusText = cur.getString(3)
                    val fieldsJson = cur.getString(4)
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
            db.rawQuery("SELECT entity_id, vector FROM embeddings", null).use { cur ->
                while (cur.moveToNext()) {
                    val eid = cur.getString(0)
                    val blob = cur.getBlob(1) ?: continue
                    if (blob.size == dim * 4 && entitiesMap.containsKey(eid)) {
                        embIds.add(eid)
                        embBlobs.add(blob)
                    }
                }
            }

            val flatVectors = FloatArray(embBlobs.size * dim)
            for (i in embBlobs.indices) {
                val bb = ByteBuffer.wrap(embBlobs[i]).order(ByteOrder.LITTLE_ENDIAN)
                val base = i * dim
                var normSq = 0.0f
                for (c in 0 until dim) {
                    val v = bb.float
                    flatVectors[base + c] = v
                    normSq += v * v
                }
                if (normSq > 1e-12f) {
                    val inv = 1.0f / sqrt(normSq)
                    for (c in 0 until dim) {
                        flatVectors[base + c] *= inv
                    }
                }
            }

            val meta = buildPackMeta(metaMap, file, entitiesMap.size, embBlobs.size)
            val version = ++loadCounter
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
        val packId = metaMap["pack_id"]?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("无效特征库：缺少 pack_id")
        return PackMeta(
            packId = packId,
            packName = metaMap["pack_name"] ?: packId,
            description = metaMap["description"] ?: "",
            revision = metaMap["revision"]?.toIntOrNull() ?: 1,
            modelId = metaMap["model_id"] ?: "inspireface:Pikachu:4.0",
            embeddingDim = metaMap["embedding_dim"]?.toIntOrNull() ?: 512,
            // Packs may come from anywhere: a threshold of 0 or NaN would match every face.
            recommendedThreshold = metaMap["recommended_threshold"]?.toFloatOrNull()
                ?.takeUnless { it.isNaN() }
                ?.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
                ?: DEFAULT_THRESHOLD,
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
                map[cur.getString(0)] = cur.getString(1)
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

    private fun validateModelCompatibility(modelId: String) {
        require(modelId.startsWith("inspireface:Pikachu", ignoreCase = true)) {
            "模型不兼容：该特征库使用 $modelId，当前 App 引擎为 inspireface:Pikachu:4.0"
        }
    }

    private fun packFileFor(packId: String): File {
        val safe = packId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(packsDir, "$safe.facepack")
    }

    private fun isSqliteHeader(bytes: ByteArray): Boolean {
        val header = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        if (bytes.size < header.size) return false
        for (i in header.indices) {
            if (bytes[i] != header[i]) return false
        }
        return true
    }

    private fun readAllBytes(input: InputStream): ByteArray {
        val buf = ByteArrayOutputStream()
        val chunk = ByteArray(16384)
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            buf.write(chunk, 0, n)
        }
        return buf.toByteArray()
    }

    companion object {
        const val DEFAULT_THRESHOLD = 0.48f
        private const val MIN_THRESHOLD = 0.30f
        private const val MAX_THRESHOLD = 0.75f
        private const val KEY_ACTIVE_PACK_ID = "active_pack_id"
        private const val KEY_THRESHOLD = "similarity_threshold"
        private const val KEY_OTA_URL = "ota_manifest_url"
        private const val KEY_WORKER_URL = "worker_base_url"
        private const val KEY_WORKER_KEY = "worker_api_key"
        private const val KEY_AUTO_ACTION = "auto_action_enabled"
        private const val KEY_AUTO_SYNC_HOURS = "auto_sync_interval_hours"
        private const val KEY_LAST_SYNC_MS = "last_sync_timestamp_ms"
        private const val KEY_DIAG = "show_diagnostics"
        private const val KEY_FACE_HOLD_SEC = "face_hold_seconds"
    }
}
