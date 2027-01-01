package com.lordstryfe.drivebay.remote

import com.lordstryfe.drivebay.ServerAddress
import java.net.URI
import java.net.URLEncoder

/** Drivebay remote-desktop addresses. Same host and port as the file browser. */
object RemoteDesktopUrls {
    fun origin(serverUrl: String): String = ServerAddress.homeUrl(serverUrl).trimEnd('/')

    fun statusUrl(serverUrl: String): String = origin(serverUrl) + "/api/remote-desktop/status"

    fun sessionUrl(serverUrl: String): String = origin(serverUrl) + "/api/remote-desktop/session"

    fun websocketUrl(serverUrl: String, token: String): String {
        val origin = origin(serverUrl)
        val wsOrigin = when {
            origin.startsWith("https://") -> "wss://" + origin.removePrefix("https://")
            origin.startsWith("http://") -> "ws://" + origin.removePrefix("http://")
            else -> origin
        }
        val encoded = URLEncoder.encode(token, "UTF-8")
        return "$wsOrigin/api/remote-desktop/ws?token=$encoded"
    }

    fun isRemoteDesktopUrl(raw: String): Boolean {
        val uri = try {
            URI(ServerAddress.normalize(raw))
        } catch (_: Exception) {
            return false
        }
        val path = (uri.path ?: "").let { if (it.length > 1 && it.endsWith("/")) it.dropLast(1) else it }
        return path == "/remote"
    }
}
