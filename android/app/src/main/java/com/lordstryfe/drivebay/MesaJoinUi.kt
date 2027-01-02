package com.lordstryfe.drivebay

import org.json.JSONObject

/**
 * Pure UI and state rules for phone-to-phone and phone-to-desktop joining in My devices.
 * Kept free of Android framework dependencies so JVM unit tests cover them directly.
 */
object MesaJoinUi {
    /**
     * A saved outbound token that is not known to be shared-folders-only ("shares")
     * lets this phone open the peer's drives without asking to join again.
     * Applies equally to computer hosts and phone hosts (including reciprocal full grants).
     */
    fun hasOpenGrant(token: String?, scope: String?): Boolean {
        if (token.isNullOrBlank()) return false
        return scope.orEmpty() != "shares"
    }

    /**
     * True when the host's /api/link/request response means a human still has to tap Approve.
     * When the host already trusts this device (granted: true), no approval-wait dialog is needed.
     */
    fun needsApprovalWait(requestResponse: JSONObject?): Boolean =
        requestResponse?.optBoolean("granted", false) != true

    /** Inbound PhoneShareStore pairs belonging to one listed machine id. */
    fun pairsForMachine(pairs: List<PhonePair>, machineId: String): List<PhonePair> {
        if (machineId.isBlank()) return emptyList()
        return pairs.filter { it.machineId == machineId }
    }

    /**
     * Pairs that can access this phone's storage but are not represented by any row
     * in the current account machine list (for example a 6-digit code pairing or a
     * removed/other-account device).
     */
    fun unlistedAccessPairs(pairs: List<PhonePair>, listedMachineIds: Set<String>): List<PhonePair> =
        pairs.filter { it.machineId.isBlank() || it.machineId !in listedMachineIds }

    const val EXPIRED_MESSAGE = "That request expired or was removed. Ask again."

    /**
     * Message to show when a join poll means the request will never be approved, or null to keep polling.
     * Denied: 403 with denied:true (phone host, 3.40.2). Gone: 409 with missing:true (denied on a computer, expired, removed).
     */
    fun pollStopMessage(status: Int, body: String, hostName: String): String? {
        val json = runCatching { org.json.JSONObject(body.ifBlank { "{}" }) }.getOrNull() ?: return null
        if (status == 403 && json.optBoolean("denied")) {
            val error = json.optString("error")
            return error.ifBlank { hostName.ifBlank { "That device" } + " denied this request." }
        }
        if (status == 409 && json.optBoolean("missing")) return EXPIRED_MESSAGE
        return null
    }
}
