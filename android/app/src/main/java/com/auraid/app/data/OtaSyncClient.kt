package com.auraid.app.data

import com.auraid.app.BuildConfig
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

/**
 * Resilient differential OTA updater supporting BOTH:
 *  - Authenticated Remote Gateway (`/v1/sync/manifest.json`, HMAC-SHA256 v2 signed)
 *  - Plain static HTTPS directories (`manifest.json`)
 *
 * Enforces HTTPS in release builds, same-origin artifact resolution, mandatory SHA-256 checks,
 * no cross-origin credential forwarding, and bounded streaming downloads.
 */
class OtaSyncClient(private val store: FacePackStore) {

    companion object {
        private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
        private const val MAX_PATCH_BYTES = 32 * 1024 * 1024
        private const val MAX_PACK_BYTES = 150L * 1024L * 1024L
        private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")
    }

    data class SyncResult(
        val updated: Boolean,
        val message: String,
        val packMeta: PackMeta?
    )

    private data class PatchEntry(
        val fromRevision: Int,
        val toRevision: Int,
        val file: String,
        val sha256: String,
        val sizeBytes: Long
    )

    fun syncFromManifestUrl(
        manifestUrl: String,
        apiKey: String = store.workerApiKey,
        onProgress: (String) -> Unit
    ): SyncResult {
        val cleanUrl = manifestUrl.trim()
        validateScheme(cleanUrl)

        // Only attach HMAC credentials when talking to the configured gateway origin
        val effectiveApiKey = if (apiKey.isNotBlank() && WorkerAuth.isSameOrigin(cleanUrl, store.workerBaseUrl)) {
            apiKey
        } else {
            ""
        }

        onProgress("正在检查云端特征库版本…")
        val manifestBytes = httpGetBytesWithRetry(cleanUrl, effectiveApiKey, MAX_MANIFEST_BYTES)
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        require(manifest.optString("format") == "facepack-manifest/1") {
            "无效的 manifest.json 格式"
        }

        val packId = manifest.getString("pack_id").trim()
        val latestRev = manifest.getInt("latest_revision")
        val localMeta = store.listInstalledPacks().firstOrNull { it.packId == packId }

        if (localMeta != null && localMeta.revision >= latestRev) {
            if (store.activeMeta()?.packId != packId) {
                store.activatePack(packId)
            }
            store.lastSyncTimestampMs = System.currentTimeMillis()
            return SyncResult(
                updated = false,
                message = "已是最新版本（v${localMeta.revision}）",
                packMeta = store.activeMeta()
            )
        }

        val fullObj = manifest.getJSONObject("full_pack")
        val fullFile = fullObj.getString("file")
        val fullSha = fullObj.optString("sha256").trim()
        require(SHA256_RE.matches(fullSha)) {
            "同步清单缺少有效的完整包 SHA-256 校验值"
        }
        val fullSize = fullObj.optLong("size_bytes", Long.MAX_VALUE)

        // Attempt differential patch chain when local pack exists & chain is smaller than full pack
        if (localMeta != null) {
            val patchesArr = manifest.optJSONArray("patches")
            val patches = buildList {
                if (patchesArr != null) {
                    for (i in 0 until patchesArr.length()) {
                        val p = patchesArr.getJSONObject(i)
                        add(
                            PatchEntry(
                                fromRevision = p.getInt("from_revision"),
                                toRevision = p.getInt("to_revision"),
                                file = p.getString("file"),
                                sha256 = p.optString("sha256").trim(),
                                sizeBytes = p.optLong("size_bytes", 0L)
                            )
                        )
                    }
                }
            }

            val chain = findPatchChain(patches, localMeta.revision, latestRev)
            val chainBytes = chain?.sumOf { it.sizeBytes } ?: Long.MAX_VALUE
            if (!chain.isNullOrEmpty() && chainBytes < fullSize) {
                try {
                    var latestMeta = localMeta
                    for ((idx, step) in chain.withIndex()) {
                        require(SHA256_RE.matches(step.sha256)) {
                            "补丁缺少有效的 SHA-256 校验值: ${step.file}"
                        }
                        onProgress("正在下载差分补丁 ${idx + 1}/${chain.size}（v${step.fromRevision} → v${step.toRevision}）…")
                        val patchUrl = resolveSameOriginUrl(cleanUrl, step.file)
                        val bytes = httpGetBytesWithRetry(patchUrl, effectiveApiKey, MAX_PATCH_BYTES)
                        require(WorkerAuth.sha256Hex(bytes).equals(step.sha256, ignoreCase = true)) {
                            "补丁校验失败 (SHA-256 mismatch): ${step.file}"
                        }
                        onProgress("正在合入增量补丁 v${step.fromRevision} → v${step.toRevision}…")
                        latestMeta = store.applyPatchBytes(bytes).first
                    }
                    require(latestMeta.packId == packId && latestMeta.revision == latestRev) {
                        "增量更新后版本不一致"
                    }
                    store.lastSyncTimestampMs = System.currentTimeMillis()
                    return SyncResult(
                        updated = true,
                        message = "差分增量更新完成（v${localMeta.revision} → v${latestMeta.revision}，仅下载 ${chainBytes / 1024} KB）",
                        packMeta = latestMeta
                    )
                } catch (_: Exception) {
                    onProgress("差分合入异常，自动切换全量自愈同步…")
                }
            }
        }

        // Full pack streaming download directly to temp file with incremental SHA-256 verification
        onProgress("正在下载完整特征库 v$latestRev…")
        val fullUrl = resolveSameOriginUrl(cleanUrl, fullFile)
        val tmpFile = File.createTempFile("ota_pack_", ".tmp")
        try {
            val actualSha = httpDownloadFileWithRetry(fullUrl, effectiveApiKey, tmpFile, MAX_PACK_BYTES)
            require(actualSha.equals(fullSha, ignoreCase = true)) {
                "完整特征库校验失败 (SHA-256 mismatch)"
            }
            onProgress("正在校验并原子加载特征库…")
            val imported = store.importFacePackFile(tmpFile, expectedPackId = packId, expectedRevision = latestRev)
            store.lastSyncTimestampMs = System.currentTimeMillis()
            return SyncResult(
                updated = true,
                message = "已同步完整特征库「${imported.packName}」v${imported.revision}（${imported.entityCount} 人）",
                packMeta = imported
            )
        } finally {
            if (tmpFile.exists()) tmpFile.delete()
        }
    }

    private fun validateScheme(urlStr: String) {
        if (BuildConfig.DEBUG) {
            require(urlStr.startsWith("https://") || urlStr.startsWith("http://")) {
                "请输入有效的 https:// 或 http:// manifest.json 地址"
            }
        } else {
            require(urlStr.startsWith("https://")) {
                "安全策略：正式版本仅允许通过 https:// 同步特征库"
            }
        }
    }

    private fun findPatchChain(patches: List<PatchEntry>, fromRev: Int, toRev: Int): List<PatchEntry>? {
        val chain = ArrayList<PatchEntry>()
        var cur = fromRev
        val visited = HashSet<Int>()
        while (cur < toRev) {
            if (!visited.add(cur)) return null
            val next = patches
                .filter { it.fromRevision == cur && it.toRevision <= toRev }
                .maxByOrNull { it.toRevision }
                ?: return null
            chain.add(next)
            cur = next.toRevision
        }
        return if (cur == toRev) chain else null
    }

    private fun resolveSameOriginUrl(baseUrl: String, relative: String): String {
        val cleanRel = relative.trim()
        require(cleanRel.isNotEmpty() && !cleanRel.contains("..") && !cleanRel.contains("\\")) {
            "同步清单包含非法文件路径: $relative"
        }
        val relUri = URI(cleanRel)
        require(!relUri.isAbsolute && relUri.host == null && !cleanRel.startsWith("//")) {
            "安全策略：禁止从外部域拉取特征库文件"
        }
        val resolved = URI(baseUrl).resolve(relUri).toString()
        require(WorkerAuth.isSameOrigin(resolved, baseUrl)) {
            "安全策略：特征库文件必须与同步清单同源"
        }
        return resolved
    }

    private fun httpGetBytesWithRetry(urlStr: String, apiKey: String, maxBytes: Int, maxAttempts: Int = 2): ByteArray {
        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            try {
                return httpGetBytes(urlStr, apiKey, maxBytes)
            } catch (e: Throwable) {
                lastError = e
                if (attempt < maxAttempts) {
                    try { Thread.sleep(800L * attempt) } catch (_: InterruptedException) {}
                }
            }
        }
        throw lastError ?: IllegalStateException("网络下载失败")
    }

    private fun httpDownloadFileWithRetry(
        urlStr: String,
        apiKey: String,
        destFile: File,
        maxBytes: Long,
        maxAttempts: Int = 2
    ): String {
        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            try {
                return httpDownloadFile(urlStr, apiKey, destFile, maxBytes)
            } catch (e: Throwable) {
                lastError = e
                if (attempt < maxAttempts) {
                    try { Thread.sleep(800L * attempt) } catch (_: InterruptedException) {}
                }
            }
        }
        throw lastError ?: IllegalStateException("网络下载失败")
    }

    private fun httpGetBytes(urlStr: String, apiKey: String, maxBytes: Int): ByteArray {
        val url = URL(urlStr)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 35_000
            requestMethod = "GET"
            instanceFollowRedirects = false
            WorkerAuth.applyAuthHeaders(this, "GET", url, null, apiKey)
        }
        try {
            val code = conn.responseCode
            if (code == 401 || code == 403) {
                throw IllegalStateException("同步鉴权失败 ($code)，请检查访问密钥")
            }
            if (code in 300..399) {
                throw IllegalStateException("安全策略：拒绝同步请求重定向 ($code)")
            }
            require(code in 200..299) { "HTTP 请求失败 ($code)" }
            val out = ByteArrayOutputStream()
            var total = 0
            conn.inputStream.use { inp ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IllegalStateException("下载内容超过安全大小上限")
                    }
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    private fun httpDownloadFile(urlStr: String, apiKey: String, destFile: File, maxBytes: Long): String {
        val url = URL(urlStr)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 60_000
            requestMethod = "GET"
            instanceFollowRedirects = false
            WorkerAuth.applyAuthHeaders(this, "GET", url, null, apiKey)
        }
        try {
            val code = conn.responseCode
            if (code == 401 || code == 403) {
                throw IllegalStateException("同步鉴权失败 ($code)，请检查访问密钥")
            }
            if (code in 300..399) {
                throw IllegalStateException("安全策略：拒绝特征库下载重定向 ($code)")
            }
            require(code in 200..299) { "HTTP 请求失败 ($code)" }
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            conn.inputStream.use { inp ->
                FileOutputStream(destFile).use { fos ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            throw IllegalStateException("特征库体积超过安全上限")
                        }
                        md.update(buf, 0, n)
                        fos.write(buf, 0, n)
                    }
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        } finally {
            conn.disconnect()
        }
    }
}
