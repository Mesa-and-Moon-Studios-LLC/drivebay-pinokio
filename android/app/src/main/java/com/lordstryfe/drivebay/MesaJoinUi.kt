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
}
