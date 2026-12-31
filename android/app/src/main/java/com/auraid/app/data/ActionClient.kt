package com.auraid.app.data

import android.os.SystemClock
import com.auraid.app.BuildConfig
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Executes live Action queries strictly through the configured AuraID Remote Gateway.
 * Phone NEVER touches raw upstream endpoints or transmits raw upstream DB rows — only sends
 * opaque normalized identifiers and receives standardized `aura-response/2` UI blocks.
 */
class ActionClient(private val store: FacePackStore) {

    companion object {
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private val SAFE_ENDPOINT_RE = Regex("^/[a-zA-Z0-9/_-]{1,128}$")
    }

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
        if (BuildConfig.DEBUG) {
            require(base.startsWith("https://") || base.startsWith("http://")) {
                "请先在「特征库与同步」中配置远程网关地址"
            }
        } else {
            require(base.startsWith("https://")) {
                "安全策略：正式版本远程网关地址必须使用 https://"
            }
        }

        // Enforce strict relative path regex & same-origin resolution against configured gateway
        val rel = if (action.endpoint.startsWith("/")) action.endpoint else "/${action.endpoint}"
        require(SAFE_ENDPOINT_RE.matches(rel) && !rel.contains("..")) {
            "安全策略：Action 路由路径不合法，已拒绝请求"
        }
        val baseUri = URI(base)
        val querySuffix = if (forceRefresh) "?refresh=1" else ""
        val endpoint = "$base$rel$querySuffix"
        require(WorkerAuth.isSameOrigin(endpoint, baseUri.toString())) {
            "安全策略：Action 请求目标与已配置网关不同源"
        }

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
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            WorkerAuth.applyAuthHeaders(this, "POST", url, bodyBytes, apiKey)
        }

        return try {
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            if (code in 300..399) {
                throw IllegalStateException("安全策略：拒绝网关重定向 ($code)")
            }
            if (code == 401 || code == 403) {
                throw IllegalStateException("密钥认证失败 ($code)，请检查访问密钥")
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respBytes = ByteArrayOutputStream().use { out ->
                stream?.use { inp ->
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_RESPONSE_BYTES) {
                            throw IllegalStateException("网关返回体超过安全大小上限")
                        }
                        out.write(buf, 0, n)
                    }
                }
                out.toByteArray()
            }
            val text = String(respBytes, Charsets.UTF_8)
            val parsed = runCatching { ActionResponse.parse(text) }.getOrElse {
                throw IllegalStateException("远程网关返回格式异常 ($code)")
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
