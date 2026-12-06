package com.novahub.app

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lightweight Sunshine host probe. This validates that the host's control API is
 * reachable; it deliberately does not claim to establish a streaming session.
 */
object SunshineHostClient {
    fun probe(host: String, httpPort: Int): JSONObject {
        val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
        val urlHost = if (cleanHost.contains(":")) "[$cleanHost]" else cleanHost
        require(cleanHost.isNotBlank() && cleanHost.length <= 253)
        require(httpPort in 1..65535)

        // Sunshine HTTPS is five ports below its configured HTTP base port.
        val basePorts = linkedSetOf(httpPort, 47989)
        var lastError = "Sunshine could not be reached"
        for (basePort in basePorts) {
            for ((scheme, port) in listOf("http" to basePort, "https" to (basePort - 5))) {
                if (port !in 1..65535) continue
                var connection: HttpURLConnection? = null
                try {
                    connection = URL("$scheme://$urlHost:$port/serverinfo").openConnection() as HttpURLConnection
                    connection.connectTimeout = 2500
                    connection.readTimeout = 2500
                    connection.requestMethod = "GET"
                    connection.setRequestProperty("User-Agent", "NovaLink/0.3")
                    val code = connection.responseCode
                    val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                    val body = stream?.bufferedReader()?.use { it.readText().take(32768) }.orEmpty()
                    if (code in 200..299 && body.contains("<") && body.contains("root")) {
                        val version = Regex("<appversion>(.*?)</appversion>", RegexOption.IGNORE_CASE)
                            .find(body)?.groupValues?.getOrNull(1).orEmpty()
                        val hostname = Regex("<hostname>(.*?)</hostname>", RegexOption.IGNORE_CASE)
                            .find(body)?.groupValues?.getOrNull(1).orEmpty()
                        return JSONObject()
                            .put("ok", true)
                            .put("host", cleanHost)
                            .put("port", basePort)
                            .put("httpPort", basePort)
                            .put("httpsPort", basePort - 5)
                            .put("scheme", scheme)
                            .put("version", version)
                            .put("hostname", hostname)
                            .put("message", "Sunshine is reachable")
                    }
                    lastError = "Sunshine responded with HTTP $code"
                } catch (e: Exception) {
                    lastError = e.message ?: lastError
                } finally {
                    connection?.disconnect()
                }
            }
        }
        return JSONObject()
            .put("ok", false)
            .put("host", cleanHost)
            .put("message", lastError)
    }
}
