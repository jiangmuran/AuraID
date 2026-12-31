package com.auraid.app.data

import android.os.SystemClock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Executes live Action queries strictly through the configured Cloudflare Worker Edge Gateway.
 * Phone NEVER touches raw upstream endpoints or transmits raw upstream DB rows — only sends
 * opaque normalized identifiers and receives standardized `aura-response/2` UI blocks.
 */
class ActionClient(private val store: FacePackStore) {

    private data class CachedAction(
        val response: ActionResponse,
        val expiresAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CachedAction>()

    fun clearCache() {
        cache.clear()
    }

    fun execute(
        entity: FaceEntity,
        action: ActionSpec,
        forceRefresh: Boolean = false
    ): ActionResponse {
        val cacheKey = "${entity.entityId}:${action.id}"
        val now = SystemClock.elapsedRealtime()
        if (!forceRefresh) {
            val hit = cache[cacheKey]
            if (hit != null && now < hit.expiresAtMs) {
                return hit.response
            }
        }

        val base = store.workerBaseUrl.trim().trimEnd('/')
        val apiKey = store.workerApiKey.trim()
        require(base.startsWith("http://") || base.startsWith("https://")) {
            "请先在「特征库与同步」中配置 Cloudflare Worker 网关地址"
        }

        // Enforce strict gateway routing: relative endpoints always resolve against the Cloudflare Worker
        require(!action.endpoint.startsWith("http://") && !action.endpoint.startsWith("https://")) {
            "安全策略：Action 只能通过 Cloudflare Worker 相对路径转发，禁止直连上游地址"
        }
        val rel = if (action.endpoint.startsWith("/")) action.endpoint else "/${action.endpoint}"
        val endpoint = "$base$rel"

        val paramsObj = JSONObject()
        entity.refCode?.let { paramsObj.put("ref_code", it) }

        val payload = JSONObject().apply {
            put("schema", "aura-action-request/2")
            put("action_id", action.id)
            put("pack_id", store.activeMeta()?.packId ?: "")
            put("entity_id", entity.entityId)
            put("entity_type", entity.entityType ?: "")
            put("raw_id", entity.rawId)
            put("params", paramsObj)
        }
        val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)

        val url = URL(endpoint)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            WorkerAuth.applyAuthHeaders(this, "POST", url, bodyBytes, apiKey)
        }

        return try {
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val respBytes = ByteArrayOutputStream().use { out ->
                stream?.use { inp ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.toByteArray()
            }
            val text = String(respBytes, Charsets.UTF_8)
            if (code == 401 || code == 403) {
                throw IllegalStateException("密钥认证失败 ($code)，请检查访问密钥")
            }
            val parsed = runCatching { ActionResponse.parse(text) }.getOrElse {
                throw IllegalStateException("边缘网关返回格式异常 ($code)")
            }
            if (!parsed.ok) {
                throw IllegalStateException(parsed.error ?: "查询失败 ($code)")
            }
            if (action.cacheTtlSec > 0) {
                cache[cacheKey] = CachedAction(
                    response = parsed,
                    expiresAtMs = now + action.cacheTtlSec * 1000L
                )
            }
            parsed
        } finally {
            conn.disconnect()
        }
    }
}
