package com.auraid.app.data

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

/**
 * Zero-backend static HTTPS/HTTP differential OTA updater.
 * Reads manifest.json, applies sequential .facepatch files when available,
 * or falls back cleanly to downloading the full .facepack with SHA-256 verification.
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

    fun syncFromManifestUrl(manifestUrl: String, onProgress: (String) -> Unit): SyncResult {
        val cleanUrl = manifestUrl.trim()
        require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
            "请输入有效的 http:// 或 https:// manifest.json 地址"
        }

        onProgress("正在检查特征库版本…")
        val manifestBytes = httpGet(cleanUrl)
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        require(manifest.optString("format") == "facepack-manifest/1") {
            "无效的 manifest.json 格式"
        }

        val packId = manifest.getString("pack_id")
        val latestRev = manifest.getInt("latest_revision")
        val localMeta = store.listInstalledPacks().firstOrNull { it.packId == packId }

        if (localMeta != null && localMeta.revision >= latestRev) {
            if (store.activeMeta()?.packId != packId) {
                store.activatePack(packId)
            }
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

        // Try sequential differential patch chain if we already have this pack installed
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
                var latestMeta = localMeta
                for ((idx, step) in chain.withIndex()) {
                    onProgress("正在下载差分补丁 ${idx + 1}/${chain.size}（v${step.fromRevision} → v${step.toRevision}）…")
                    val patchUrl = resolveUrl(cleanUrl, step.file)
                    val bytes = httpGet(patchUrl)
                    if (step.sha256.isNotBlank()) {
                        require(sha256Hex(bytes).equals(step.sha256, ignoreCase = true)) {
                            "补丁校验失败 (SHA-256 mismatch): ${step.file}"
                        }
                    }
                    onProgress("正在合并增量变更 v${step.fromRevision} → v${step.toRevision}…")
                    latestMeta = store.applyPatchBytes(bytes).first
                }
                return SyncResult(
                    updated = true,
                    message = "差分增量更新完成（v${localMeta.revision} → v${latestMeta.revision}，下载 ${chainBytes / 1024} KB）",
                    packMeta = latestMeta
                )
            }
        }

        // Fallback: full pack download
        onProgress("正在下载完整特征库 v$latestRev…")
        val fullUrl = resolveUrl(cleanUrl, fullFile)
        val packBytes = httpGet(fullUrl)
        if (fullSha.isNotBlank()) {
            require(sha256Hex(packBytes).equals(fullSha, ignoreCase = true)) {
                "完整特征库校验失败 (SHA-256 mismatch)"
            }
        }
        onProgress("正在加载特征库…")
        val imported = store.importFacePackBytes(packBytes)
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

    private fun httpGet(urlStr: String): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 30_000
            requestMethod = "GET"
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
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

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
