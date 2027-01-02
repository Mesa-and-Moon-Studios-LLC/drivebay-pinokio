package com.lordstryfe.drivebay.remote

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

data class HttpResult(val status: Int, val body: String)

object DrivebayHttp {
    fun request(
        method: String,
        url: String,
        cookie: String,
        userAgent: String,
        body: String? = null,
    ): HttpResult {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", userAgent)
            if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
            val origin = url.substringBefore("/api/")
            setRequestProperty("Origin", origin)
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (body != null) {
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
            }.orEmpty()
            return HttpResult(status, text)
        } finally {
            connection.disconnect()
        }
    }
}
