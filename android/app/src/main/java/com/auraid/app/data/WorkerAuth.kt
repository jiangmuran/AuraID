package com.auraid.app.data

import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signs outbound requests to the AuraID Cloudflare Worker using HMAC-SHA256
 * (`X-Aura-Timestamp` + `X-Aura-Signature`) with replay protection.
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
        val canonical = "${method.uppercase()}\n$path\n$ts\n$bodyHash"
        val sig = hmacSha256Hex(secret, canonical)

        conn.setRequestProperty("X-Aura-Timestamp", ts)
        conn.setRequestProperty("X-Aura-Signature", sig)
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
