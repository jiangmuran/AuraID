package com.auraid.app.data

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Resilient differential OTA updater supporting BOTH:
 *  - Authenticated Cloudflare Worker R2 gateway (`/v1/sync/manifest.json`, HMAC-SHA256 signed)
 *  - Plain static HTTPS/HTTP directories (`manifest.json`)
 *
 * Handles new phones, wiped local data, version gaps, SHA-256 verification, and transient retries.
 */
class OtaSyncClient(private val store: FacePackStore) {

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
        require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
            "请输入有效的 http:// 或 https:// manifest.json 地址"
        }

        onProgress("正在检查云端特征库版本…")
        val manifestBytes = httpGetWithRetry(cleanUrl, apiKey)
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        require(manifest.optString("format") == "facepack-manifest/1") {
            "无效的 manifest.json 格式"
        }

        val packId = manifest.getString("pack_id")
        val latestRev = manifest.getInt("latest_revision")
        val localMeta = store.listInstalledPacks().firstOrNull { it.packId == packId }

        // Earlier versions could drop vectors while patching yet still reach the latest revision; repair those in full.
        val lostVectors = localMeta != null && localMeta.revision == latestRev &&
            localMeta.embeddingCount < manifest.optInt("embedding_count", 0)

        if (localMeta != null && localMeta.revision >= latestRev && !lostVectors) {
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
        val fullSha = fullObj.optString("sha256")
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
                                sha256 = p.optString("sha256"),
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
                        onProgress("正在下载差分补丁 ${idx + 1}/${chain.size}（v${step.fromRevision} → v${step.toRevision}）…")
                        val patchUrl = resolveUrl(cleanUrl, step.file)
                        val bytes = httpGetWithRetry(patchUrl, apiKey)
                        if (step.sha256.isNotBlank()) {
                            require(WorkerAuth.sha256Hex(bytes).equals(step.sha256, ignoreCase = true)) {
                                "补丁校验失败 (SHA-256 mismatch): ${step.file}"
                            }
                        }
                        onProgress("正在合入增量补丁 v${step.fromRevision} → v${step.toRevision}…")
                        latestMeta = store.applyPatchBytes(bytes).first
                    }
                    store.lastSyncTimestampMs = System.currentTimeMillis()
                    return SyncResult(
                        updated = true,
                        message = "差分增量更新完成（v${localMeta.revision} → v${latestMeta.revision}，仅下载 ${chainBytes / 1024} KB）",
                        packMeta = latestMeta
                    )
                } catch (_: Exception) {
                    // Self-healing fallback: if patch chain fails for any reason (corrupted local DB, etc.), pull full pack!
                    onProgress("差分合入异常，自动切换全量自愈同步…")
                }
            }
        }

        // Full pack bootstrap / recovery (new phone, wiped data, or large version gap)
        onProgress("正在下载完整特征库 v$latestRev…")
        val fullUrl = resolveUrl(cleanUrl, fullFile)
        val packBytes = httpGetWithRetry(fullUrl, apiKey)
        if (fullSha.isNotBlank()) {
            require(WorkerAuth.sha256Hex(packBytes).equals(fullSha, ignoreCase = true)) {
                "完整特征库校验失败 (SHA-256 mismatch)"
            }
        }
        onProgress("正在校验并原子加载特征库…")
        val imported = store.importFacePackBytes(packBytes)
        store.lastSyncTimestampMs = System.currentTimeMillis()
        return SyncResult(
            updated = true,
            message = "已同步完整特征库「${imported.packName}」v${imported.revision}（${imported.entityCount} 人）",
            packMeta = imported
        )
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

    private fun resolveUrl(baseUrl: String, relative: String): String {
        return URI(baseUrl).resolve(relative).toString()
    }

    private fun httpGetWithRetry(urlStr: String, apiKey: String, maxAttempts: Int = 2): ByteArray {
        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            try {
                return httpGet(urlStr, apiKey)
            } catch (e: Throwable) {
                lastError = e
                if (attempt < maxAttempts) {
                    try { Thread.sleep(800L * attempt) } catch (_: InterruptedException) {}
                }
            }
        }
        throw lastError ?: IllegalStateException("网络下载失败")
    }

    private fun httpGet(urlStr: String, apiKey: String): ByteArray {
        val url = URL(urlStr)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 35_000
            requestMethod = "GET"
            instanceFollowRedirects = true
            WorkerAuth.applyAuthHeaders(this, "GET", url, null, apiKey)
        }
        try {
            val code = conn.responseCode
            if (code == 401 || code == 403) {
                throw IllegalStateException("同步鉴权失败 ($code)，请检查访问密钥")
            }
            require(code in 200..299) { "HTTP 请求失败 ($code): $urlStr" }
            val out = ByteArrayOutputStream()
            conn.inputStream.use { inp ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }
}
