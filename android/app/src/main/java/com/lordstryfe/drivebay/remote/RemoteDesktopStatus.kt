package com.lordstryfe.drivebay.remote

import org.json.JSONObject

data class RemoteDesktopStatus(
    val enabled: Boolean,
    val active: Boolean,
    val error: String? = null,
) {
    companion object {
        fun parse(httpStatus: Int, body: String): RemoteDesktopStatus {
            if (httpStatus == 401) return RemoteDesktopStatus(false, false, "Sign in to Drivebay first.")
            val json = try {
                JSONObject(body)
            } catch (_: Exception) {
                return RemoteDesktopStatus(false, false, "Could not read remote desktop status.")
            }
            if (httpStatus !in 200..299) {
                return RemoteDesktopStatus(false, false, json.optString("error", "Remote desktop is unavailable."))
            }
            return RemoteDesktopStatus(
                enabled = json.optBoolean("enabled", false),
                active = json.optBoolean("active", false),
            )
        }

        fun sessionToken(httpStatus: Int, body: String): String {
            val json = try {
                JSONObject(body)
            } catch (_: Exception) {
                throw IllegalStateException("Could not start a remote desktop session.")
            }
            if (httpStatus !in 200..299) {
                throw IllegalStateException(json.optString("error", "Could not start a remote desktop session."))
            }
            val token = json.optString("token")
            if (token.isBlank()) throw IllegalStateException("Remote desktop token was missing.")
            return token
        }
    }
}
