package com.auraid.app.data

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signs outbound requests to the AuraID Remote Gateway using HMAC-SHA256 v2:
 * (`X-Aura-Sig-Version: 2`, `X-Aura-Timestamp`, `X-Aura-Signature`)
 * binding method, host, path+query, timestamp, and SHA-256(body).
 */
object WorkerAuth {
    fun applyAuthHeaders(
        conn: HttpURLConnection,
        method: String,
        url: URL,
        bodyBytes: ByteArray?,
        apiKey: String
    ) {
        val secret = apiKey.trim()
        if (secret.isEmpty()) return

        val ts = (System.currentTimeMillis() / 1000L).toString()
        val bodyHash = sha256Hex(bodyBytes ?: ByteArray(0))
        val path = url.path.ifBlank { "/" }
        val pathAndQuery = if (!url.query.isNullOrEmpty()) "$path?${url.query}" else path
        val host = hostWithNonDefaultPort(url)
        val canonical = "${method.uppercase()}\n$host\n$pathAndQuery\n$ts\n$bodyHash"
        val sig = hmacSha256Hex(secret, canonical)

        conn.setRequestProperty("X-Aura-Sig-Version", "2")
        conn.setRequestProperty("X-Aura-Timestamp", ts)
        conn.setRequestProperty("X-Aura-Signature", sig)
    }

    fun isSameOrigin(targetUrl: String, gatewayBaseUrl: String): Boolean {
        val base = gatewayBaseUrl.trim()
        if (base.isEmpty()) return false
        return runCatching {
            val a = URI(targetUrl)
            val b = URI(base)
            a.scheme.equals(b.scheme, ignoreCase = true) &&
                a.host.equals(b.host, ignoreCase = true) &&
                effectivePort(a) == effectivePort(b)
        }.getOrDefault(false)
    }

    private fun effectivePort(uri: URI): Int {
        if (uri.port > 0) return uri.port
        return when (uri.scheme?.lowercase()) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
    }

    private fun hostWithNonDefaultPort(url: URL): String {
        val h = url.host.lowercase()
        val p = url.port
        val defaultP = if (url.protocol.equals("https", ignoreCase = true)) 443 else 80
        return if (p > 0 && p != defaultP) "$h:$p" else h
    }

    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun hmacSha256Hex(secret: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val raw = mac.doFinal(message.toByteArray(Charsets.UTF_8))
        return raw.joinToString("") { "%02x".format(it) }
    }
}
