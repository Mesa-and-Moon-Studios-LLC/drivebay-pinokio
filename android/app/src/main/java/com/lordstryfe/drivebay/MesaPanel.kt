package com.lordstryfe.drivebay

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Mesa and Moon sign-in and My devices on the phone.
 * Pair tokens stay in the local vault. The cloud gets connection info only.
 */
object MesaPanel {
    private const val RISK =
        "Direct internet opens this port on the public network. Anyone who can reach that port can try to connect. Your files stay on this machine and do not pass through Mesa and Moon servers. This is less safe than Tailscale. Turn it on only if you forwarded the port yourself."

    fun bind(activity: Activity) {
        val status = activity.findViewById<TextView>(R.id.mesaStatus)
        val google = activity.findViewById<MaterialButton>(R.id.mesaGoogle)
        val apple = activity.findViewById<MaterialButton>(R.id.mesaApple)
        val email = activity.findViewById<MaterialButton>(R.id.mesaEmail)
        val signOut = activity.findViewById<MaterialButton>(R.id.mesaSignOut)
        val machines = activity.findViewById<MaterialButton>(R.id.mesaMachines)
        val hidden = activity.findViewById<CheckBox>(R.id.mesaHidden)
        val share = PhoneShareStore(activity)
        hidden.isChecked = share.hidden()
        hidden.setOnCheckedChangeListener { _, checked ->
            share.setHidden(checked)
            register(activity)
        }
        val advancedToggle = activity.findViewById<MaterialButton>(R.id.advancedToggle)
        val advancedBox = activity.findViewById<View>(R.id.advancedBox)
        advancedToggle.setOnClickListener {
            advancedBox.visibility = if (advancedBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            syncAdvancedLabel(activity)
        }
        refresh(activity, status)
        google.setOnClickListener { start(activity, "google") }
        apple.setOnClickListener { start(activity, "apple") }
        email.setOnClickListener { emailDialog(activity) }
        signOut.setOnClickListener {
            clearSession(activity)
            refresh(activity, status)
            toast(activity, "Signed out of Mesa and Moon")
        }
        machines.setOnClickListener { showMachines(activity) }
        activity.findViewById<MaterialButton>(R.id.editionButton)?.apply {
            text = "Edition: " + com.lordstryfe.drivebay.license.EditionPanel.currentEdition(activity).name
            setOnClickListener { com.lordstryfe.drivebay.license.EditionPanel.show(activity) }
        }
    }

    fun consume(activity: Activity, intent: Intent?) {
        val data = intent?.data?.toString() ?: return
        val session = MesaCloud.readBridgeSession(data) ?: return
        val prefs = activity.getSharedPreferences("drivebay_mesa", Activity.MODE_PRIVATE)
        val expected = prefs.getString("nonce", "")
        if (expected.isNullOrBlank() || session.state != expected) {
            toast(activity, "That Mesa and Moon sign-in did not match this phone.")
            return
        }
        prefs.edit().remove("nonce").apply()
        // The sign-in page already ran the Firebase sign-in. Keep the Firebase session it handed back.
        saveSession(activity, Triple(session.idToken, session.email, session.refreshToken))
        register(activity)
        refresh(activity, activity.findViewById(R.id.mesaStatus))
        toast(activity, "Signed in to Mesa and Moon")
        // The account's license follows the person. Quiet when it has none.
        com.lordstryfe.drivebay.license.EditionPanel.restoreQuietly(activity)
    }

    private fun start(activity: Activity, provider: String) {
        val config = loadConfig(activity)
        if (config == null || !config.ready) {
            toast(activity, "Add mesa-firebase.json on this phone. Drivebay keeps working without it.")
            return
        }
        val clientId = if (provider == "google") config.googleClientId else config.appleClientId
        val bridge = MesaCloud.signinBridgeUrl(config)
        if (clientId.isBlank() || bridge.isBlank()) {
            toast(activity, if (provider == "google") "Google sign-in is not configured." else "Apple sign-in is not configured.")
            return
        }
        val nonce = UUID.randomUUID().toString()
        activity.getSharedPreferences("drivebay_mesa", Activity.MODE_PRIVATE).edit().putString("nonce", nonce).apply()
        val url = MesaCloud.bridgeStartUrl(bridge, provider, nonce)
        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private class Snapshot(val machines: JSONArray, val locked: Boolean, val wraps: JSONArray, val needsPassword: Boolean = false, val raw: Directory? = null, val people: JSONObject? = null)

    @Volatile
    private var devicesGen = 0
    private val devicePool: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "mesa-devices").apply { isDaemon = true }
    }
    private const val CACHE_KEY = "mesa-devices-cache"

    private fun saveDevicesCache(activity: Activity, snap: Snapshot) {
        runCatching {
            val json = JSONObject().put("locked", snap.locked).put("wraps", snap.wraps).put("machines", snap.machines)
            CredentialVault(activity).save(CACHE_KEY, json.toString())
        }
    }

    private fun loadDevicesCache(activity: Activity): Snapshot? = runCatching {
        val text = CredentialVault(activity).load(CACHE_KEY)?.takeIf { it.isNotBlank() } ?: return null
        val json = JSONObject(text)
        Snapshot(json.getJSONArray("machines"), json.optBoolean("locked"), json.optJSONArray("wraps") ?: JSONArray())
    }.getOrNull()

    /** A quick TCP check of a device's saved address. True when something answers within the short timeout. */
    private fun reachable(machine: JSONObject): Boolean {
        val url = MesaCloud.connectionUrl(machine)
        if (url.isEmpty()) return false
        return runCatching {
            val uri = java.net.URI(url)
            val port = if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(uri.host, port), 1500) }
            true
        }.getOrDefault(false)
    }

    /**
     * Opens My devices at once. The saved list draws first, the cloud and every device are checked in parallel
     * off the main thread, and the list, join requests and status chips fill in as answers arrive.
     */
    /** Review on a join-request notification: open My devices, where Join requests are listed at the top. */
    fun openJoinRequests(activity: Activity) {
        showMachines(activity)
    }

    private fun showMachines(activity: Activity) {
        val config = loadConfig(activity)
        val session = loadSession(activity)
        if (config == null || session == null) {
            toast(activity, "Sign in to Mesa and Moon to see your devices.")
            return
        }
        val gen = ++devicesGen
        val handle = DevicesLoader.Handle()
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        body.addView(TextView(activity).apply { text = "Loading your devices\u2026"; alpha = 0.7f })
        val dialog = android.app.AlertDialog.Builder(activity)
            .setTitle(R.string.mesa_machines)
            .setView(android.widget.ScrollView(activity).apply { addView(body) })
            .setNegativeButton(R.string.close, null)
            .create()
        dialog.setOnDismissListener { handle.cancel() }
        dialog.show()

        val lock = Any()
        var snapshot: Snapshot? = null
        var fromCache = true
        var offlineNote: String? = null
        val pendingAll = JSONArray()
        val pendingNotes = mutableListOf<String>()
        val reach = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        val chips = HashMap<String, TextView>()
        val vault = CredentialVault(activity)
        val selfId = machineId(activity)

        fun chipText(row: JSONObject): String {
            val online = MesaCloud.isOnline(row.optString("lastSeen"), System.currentTimeMillis())
            val id = row.optString("machineId")
            val base = row.optString("type") + " \u00B7 " + if (online) "online" else "offline"
            return when (reach[id]) {
                true -> "$base \u00B7 reachable"
                false -> "$base \u00B7 not reachable right now"
                null -> "$base \u00B7 checking\u2026"
            }
        }

        fun updateChip(id: String) {
            activity.runOnUiThread {
                if (handle.cancelled || gen != devicesGen) return@runOnUiThread
                val chip = chips[id] ?: return@runOnUiThread
                val row = snapshot?.let { s -> (0 until s.machines.length()).map { s.machines.getJSONObject(it) }.firstOrNull { it.optString("machineId") == id } } ?: return@runOnUiThread
                chip.text = chipText(row)
            }
        }

        fun render() {
            activity.runOnUiThread {
                if (handle.cancelled || gen != devicesGen) return@runOnUiThread
                val snap = synchronized(lock) { snapshot } ?: return@runOnUiThread
                val list = snap.machines
                chips.clear()
                body.removeAllViews()
                offlineNote?.let { note ->
                    body.addView(TextView(activity).apply { text = note; textSize = 12f; alpha = 0.7f; setPadding(0, 0, 0, 8) })
                }
                val pendingCopy = synchronized(lock) { JSONArray(pendingAll.toString()) to pendingNotes.toList() }
                // Requests waiting on this phone itself (for example another phone asking to join it).
                val localPending = MesaSponsor.localPendingJson()
                val pendingRows = JSONArray().also { out ->
                    for (i in 0 until localPending.length()) out.put(localPending.getJSONObject(i))
                    for (i in 0 until pendingCopy.first.length()) out.put(pendingCopy.first.getJSONObject(i))
                }
                if (pendingRows.length() > 0 || pendingCopy.second.isNotEmpty()) {
                    body.addView(TextView(activity).apply {
                        text = "Join requests"
                        textSize = 16f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setPadding(0, 8, 0, 8)
                    })
                    for (note in pendingCopy.second) {
                        body.addView(TextView(activity).apply {
                            text = note
                            textSize = 12f
                            alpha = 0.8f
                            setPadding(0, 0, 0, 8)
                        })
                    }
                    for (i in 0 until pendingRows.length()) {
                        val req = pendingRows.getJSONObject(i)
                        body.addView(TextView(activity).apply {
                            text = MesaMembers.joinRequestCaption(req)
                            textSize = 14f
                            setPadding(0, 16, 0, 0)
                        })
                        MesaMembers.joinRequestDetail(req)?.let { detail ->
                            body.addView(TextView(activity).apply {
                                text = detail
                                textSize = 12f
                                alpha = 0.7f
                            })
                        }
                        body.addView(MaterialButton(activity).apply {
                            text = "Approve"
                            isAllCaps = false
                            setOnClickListener { approvePending(activity, req, list, snap.wraps) }
                        })
                        body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                            text = "Deny"
                            isAllCaps = false
                            setOnClickListener { denyPending(activity, req) }
                        })
                    }
                }
                if (list.length() == 0) {
                    body.addView(TextView(activity).apply { text = "No devices on this login yet." })
                }
                body.addView(MaterialButton(activity).apply {
                    text = "Browse files (this phone and joined devices)"
                    isAllCaps = false
                    setOnClickListener { openExplorer(activity, null) }
                })
                if (!snap.locked) {
                    body.addView(TextView(activity).apply {
                        text = "Your own login has no join password yet. Set one on a computer (Settings, My devices) so your other devices can join it. People who invited you use their own."
                        textSize = 12f
                        setPadding(0, 8, 0, 8)
                    })
                }
                val accessPairs = PhoneShareStore(activity).pairs()
                val listedIds = mutableSetOf<String>()
                for (i in 0 until list.length()) {
                    val row = list.getJSONObject(i)
                    val id = row.optString("machineId")
                    if (id.isNotBlank()) listedIds.add(id)
                    val isSelf = id == selfId
                    body.addView(TextView(activity).apply {
                        text = row.optString("displayName") + if (isSelf) " (this phone)" else ""
                        textSize = 16f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setPadding(0, 28, 0, 0)
                    })
                    val chip = TextView(activity).apply {
                        text = if (isSelf) row.optString("type") + " \u00B7 this phone" else chipText(row)
                        textSize = 12f
                        alpha = 0.7f
                    }
                    if (!isSelf) chips[id] = chip
                    body.addView(chip)
                    if (isSelf) continue
                    val granted = hasOpenGrant(activity, row)
                    val asUser = row.optString("networkRole") == "user"
                    if (asUser && row.optString("grantLabels").isNotBlank()) {
                        body.addView(TextView(activity).apply {
                            text = "Folders: " + row.optString("grantLabels")
                            textSize = 12f
                            alpha = 0.7f
                            setPadding(0, 0, 0, 4)
                        })
                    }
                    if (asUser && !granted && CredentialVault(activity).load("link-pending-" + row.optString("machineId")).orEmpty().isNotBlank()) {
                        body.addView(TextView(activity).apply {
                            text = "Waiting for owner approval."
                            textSize = 12f
                            alpha = 0.8f
                            setPadding(0, 0, 0, 8)
                        })
                    }
                    if (asUser && !granted && row.optBoolean("assignedToMe")) {
                        body.addView(TextView(activity).apply {
                            text = "The owner gave you access to this machine. Connecting\u2026"
                            textSize = 12f
                            alpha = 0.8f
                            setPadding(0, 0, 0, 8)
                        })
                    }
                    if (granted) {
                        body.addView(MaterialButton(activity).apply {
                            text = if (asUser) "Open folders" else "Open drives"
                            isAllCaps = false
                            setOnClickListener { openDrives(activity, row) }
                        })
                    } else if (asUser) {
                        if (CredentialVault(activity).load("link-pending-" + row.optString("machineId")).orEmpty().isBlank()) {
                            body.addView(MaterialButton(activity).apply {
                                text = "Request to join"
                                isAllCaps = false
                                setOnClickListener { joinUserMachine(activity, row) }
                            })
                        }
                    } else if (snap.locked) {
                        body.addView(MaterialButton(activity).apply {
                            text = "Join"
                            isAllCaps = false
                            setOnClickListener { joinMachine(activity, row, snap.wraps) { render() } }
                        })
                    }
                    val rowActions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    val actionGap = (8 * activity.resources.displayMetrics.density).toInt()
                    fun addRowAction(label: String, onClick: () -> Unit) {
                        rowActions.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                            text = label
                            isAllCaps = false
                            minWidth = 0
                            minimumWidth = 0
                            setOnClickListener { onClick() }
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (rowActions.childCount > 0) marginStart = actionGap
                            }
                        })
                    }
                    if (granted) {
                        addRowAction("Forget") {
                            thread(name = "mesa-forget") {
                                MesaReciprocal.forgetPeer(activity, row)
                                activity.runOnUiThread {
                                    toast(activity, "Forgot that device.")
                                    dialog.dismiss()
                                    showMachines(activity)
                                }
                            }
                        }
                    }
                    if (MesaJoinUi.pairsForMachine(accessPairs, id).isNotEmpty()) {
                        addRowAction("Remove access") {
                            thread(name = "mesa-remove-access") {
                                MesaReciprocal.removeAccess(activity, row)
                                activity.runOnUiThread {
                                    toast(activity, "Removed access for that device.")
                                    dialog.dismiss()
                                    showMachines(activity)
                                }
                            }
                        }
                    }
                    if (!asUser && row.optString("tailscaleHost").isNotBlank()) {
                        addRowAction("Remote access") { remoteAccessDialog(activity, row) }
                    }
                    if (rowActions.childCount > 0) body.addView(rowActions)
                }
                val unlistedAccess = MesaJoinUi.unlistedAccessPairs(accessPairs, listedIds)
                if (unlistedAccess.isNotEmpty()) {
                    body.addView(TextView(activity).apply {
                        text = "Has access to this phone"
                        textSize = 16f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setPadding(0, 32, 0, 4)
                    })
                    for (pair in unlistedAccess) {
                        body.addView(TextView(activity).apply {
                            text = PhonePairRules.label(pair.name)
                            textSize = 15f
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            setPadding(0, 16, 0, 0)
                        })
                        body.addView(TextView(activity).apply {
                            text = if (pair.scope == "full") "Full access" else "Shared folders"
                            textSize = 12f
                            alpha = 0.7f
                            setPadding(0, 0, 0, 4)
                        })
                        body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                            text = "Remove access"
                            isAllCaps = false
                            setOnClickListener {
                                thread(name = "mesa-remove-access") {
                                    MesaReciprocal.removeAccess(activity, null, pair)
                                    activity.runOnUiThread {
                                        toast(activity, "Removed access for " + PhonePairRules.label(pair.name) + ".")
                                        dialog.dismiss()
                                        showMachines(activity)
                                    }
                                }
                            }
                        })
                    }
                }
                renderInvites(activity, body, snap, dialog)
                renderPeople(activity, body, snap, dialog)
            }
        }

        // Join-request lookup for one device. Runs in parallel with the others, with its own short timeouts.
        fun considerHost(id: String, origin: String?, name: String) {
            if (id.isBlank() || id == selfId) return
            val token = vault.load("link-$id").orEmpty()
            if (token.isBlank()) return
            val resolved = origin?.takeIf { it.isNotBlank() } ?: vault.load("link-url-$id")?.takeIf { it.isNotBlank() }
            if (resolved.isNullOrBlank()) {
                synchronized(lock) { pendingNotes.add("No reachable address for $name.") }
                return
            }
            if (origin?.isNotBlank() == true) vault.save("link-url-$id", origin)
            val found = MesaSponsor.listPending(resolved, token)
            if (found.pending.length() == 0) {
                if (found.error != null) synchronized(lock) { pendingNotes.add("Could not list join requests on $name.") }
                return
            }
            if (vault.load("link-scope-$id").orEmpty() != "full") vault.save("link-scope-$id", "full")
            synchronized(lock) { for (j in 0 until found.pending.length()) pendingAll.put(found.pending.getJSONObject(j)) }
        }

        DevicesLoader.load(
            devicePool,
            handle,
            DevicesLoader.Callbacks<Snapshot, JSONObject>(
                cached = { loadDevicesCache(activity) },
                fetch = {
                    val token = freshToken(activity, config, false)
                    var directory = token?.let { fetchDirectory(config, it, selfId) }
                    if (directory == null && token != null) {
                        // The cloud may have refused a token that still looked fine here. Get a new one and try once more.
                        directory = freshToken(activity, config, true)?.let { fetchDirectory(config, it, selfId) }
                    }
                    if (directory == null) {
                        null
                    } else {
                        val dek = loadDek(activity)
                        val people = token?.let { fresh ->
                            val latest = freshToken(activity, config, false) ?: fresh
                            MesaMembers.fetch(config.cloudApi, latest).body
                        }
                        val invited = MesaMembers.openInvitedMachines(people, selfId) { ownerUid -> loadUjk(activity, ownerUid) }
                        if (directory.locked && dek == null && invited.length() == 0 && !MesaMembers.hasInvites(people)) {
                            Snapshot(JSONArray(), true, directory.wraps, needsPassword = true, people = people)
                        } else {
                            val openedOwner = if (directory.locked && dek != null) openLocked(dek, directory.machines) else if (directory.locked && dek == null) JSONArray() else directory.machines
                            val opened = MesaMembers.mergeMachines(openedOwner, invited)
                            Snapshot(opened, directory.locked, directory.wraps, raw = directory, people = people)
                        }
                    }
                },
                machinesOf = { s -> (0 until s.machines.length()).mapNotNull { s.machines.optJSONObject(it) } },
                idOf = { it.optString("machineId") },
                afterFetch = { snap ->
                    if (!snap.needsPassword) {
                        saveDevicesCache(activity, snap)
                        lastMachines = (0 until snap.machines.length()).mapNotNull { snap.machines.optJSONObject(it) }
                        MesaSponsor.attach(activity)
                        // Machines the owner assigned this person to accept this phone without a second approval.
                        autoJoinAssigned(activity, lastMachines) { activity.runOnUiThread { if (!handle.cancelled && gen == devicesGen) render() } }
                        // Refresh this phone's own record so the other devices see it as online.
                        registerBlocking(activity, snap.raw)
                    }
                },
                perMachine = { row ->
                    val id = row.optString("machineId")
                    val phone = row.optString("type") == "phone"
                    if (id.isNotBlank() && id != selfId) {
                        reach[id] = reachable(row)
                        updateChip(id)
                        if (!phone) considerHost(id, MesaReciprocal.originOf(row), row.optString("displayName").ifBlank { "that computer" })
                    }
                },
                onList = { snap, cached ->
                    if (snap.needsPassword) {
                        activity.runOnUiThread {
                            if (handle.cancelled) return@runOnUiThread
                            dialog.dismiss()
                            askJoinPassword(activity, snap.wraps) { showMachines(activity) }
                        }
                    } else {
                        synchronized(lock) {
                            snapshot = snap
                            fromCache = cached
                            if (!cached) offlineNote = null
                        }
                        if (!cached) lastMachines = (0 until snap.machines.length()).mapNotNull { snap.machines.optJSONObject(it) }
                        render()
                    }
                },
                onFetchFailed = { hadCached ->
                    val expired = loadSession(activity) == null
                    offlineNote = if (expired) "Your Mesa and Moon sign-in expired. Sign in again."
                    else if (hadCached) "Could not reach the cloud. Showing your saved devices."
                    else "The Mesa and Moon cloud did not return devices."
                    if (hadCached) render() else activity.runOnUiThread {
                        if (handle.cancelled) return@runOnUiThread
                        body.removeAllViews()
                        body.addView(TextView(activity).apply { text = offlineNote })
                    }
                },
                onChecksDone = { render() },
            ),
        )
    }

    private fun renderInvites(activity: Activity, body: LinearLayout, snap: Snapshot, dialog: android.app.AlertDialog) {
        val people = snap.people ?: return
        val memberships = people.optJSONArray("memberships") ?: return
        if (memberships.length() == 0) return
        body.addView(TextView(activity).apply {
            text = "Invitations"
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 16, 0, 8)
        })
        body.addView(TextView(activity).apply {
            text = "These invitations are for the Google or Apple account you signed in with. Enter the user join password the owner gave you. A trusted admin device still has to approve you. After that you only see the Shared folder, your private folder, and any other folders they granted."
            textSize = 12f
            alpha = 0.7f
            setPadding(0, 0, 0, 8)
        })
        val selfId = machineId(activity)
        for (i in 0 until memberships.length()) {
            val row = memberships.optJSONObject(i) ?: continue
            val ownerUid = row.optString("ownerUid")
            val member = row.optJSONObject("member") ?: JSONObject()
            val status = member.optString("status").ifBlank { "invited" }
            val hasKey = loadUjk(activity, ownerUid) != null
            val labels = MesaMembers.grantLabels(member.optJSONArray("grants") ?: MesaMembers.defaultGrants())
            val devices = member.optJSONArray("devices") ?: JSONArray()
            val devicePending = (0 until devices.length()).any {
                val device = devices.optJSONObject(it)
                device?.optString("machineId") == selfId && device.optString("status") == "pending"
            }
            body.addView(TextView(activity).apply {
                text = member.optString("email").ifBlank { "Invited account" }
                textSize = 14f
                setPadding(0, 12, 0, 0)
            })
            val state = when {
                status == "invited" && !hasKey -> "Pending invitation. Enter the user join password to request to join."
                hasKey && devicePending -> "Waiting for owner approval."
                hasKey -> "You can see the owner's machines limited to the folders below."
                else -> "Enter the user join password to request to join."
            }
            body.addView(TextView(activity).apply {
                text = state
                textSize = 12f
                alpha = 0.8f
            })
            body.addView(TextView(activity).apply {
                text = "Folders: $labels"
                textSize = 12f
                alpha = 0.7f
                setPadding(0, 0, 0, 8)
            })
            if (!hasKey) {
                body.addView(MaterialButton(activity).apply {
                    text = "Request to join"
                    isAllCaps = false
                    setOnClickListener { askUserJoinPassword(activity, ownerUid, dialog) }
                })
            }
        }
    }

    private fun renderPeople(activity: Activity, body: LinearLayout, snap: Snapshot, dialog: android.app.AlertDialog) {
        val people = snap.people ?: return
        val members = people.optJSONArray("members") ?: JSONArray()
        body.addView(TextView(activity).apply {
            text = "People"
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 28, 0, 8)
        })
        body.addView(TextView(activity).apply {
            text = "Invite someone by their Google or Apple email. They still need your approval, and they start with the Shared folder (read-only) and their own folder."
            textSize = 12f
            alpha = 0.7f
            setPadding(0, 0, 0, 8)
        })
        body.addView(MaterialButton(activity).apply {
            text = "Invite by email"
            isAllCaps = false
            setOnClickListener { invitePersonDialog(activity, dialog) }
        })
        val mainId = MesaMembers.mainDeviceId(snap.people)
        val mainName = (0 until snap.machines.length()).mapNotNull { snap.machines.optJSONObject(it) }
            .firstOrNull { it.optString("machineId") == mainId }?.optString("displayName").orEmpty()
        body.addView(TextView(activity).apply {
            text = "Main device: " + (mainName.ifBlank { "not set" }) + ". It holds the Shared folder and each person's private folder. Only a computer can be the main device, never a phone."
            textSize = 12f
            setPadding(0, 12, 0, 4)
        })
        body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Change main device"
            isAllCaps = false
            setOnClickListener { chooseMainDeviceDialog(activity, dialog, snap.machines, mainId) }
        })
        if (members.length() == 0) {
            body.addView(TextView(activity).apply {
                text = "No one has been invited yet."
                textSize = 12f
                alpha = 0.7f
            })
            return
        }
        for (i in 0 until members.length()) {
            val member = members.getJSONObject(i)
            val key = member.optString("memberKey")
            val grants = member.optJSONArray("grants") ?: MesaMembers.defaultGrants()
            val sharedWrite = (0 until grants.length()).any {
                val row = grants.getJSONObject(it)
                (row.optString("kind") == "shared" || row.optString("path") == "shared") && row.optString("access") == "rw"
            }
            val remote = (0 until grants.length()).any { grants.getJSONObject(it).optBoolean("remoteAccess") }
            body.addView(TextView(activity).apply {
                text = member.optString("email") + " \u00B7 " + member.optString("status")
                textSize = 14f
                setPadding(0, 16, 0, 0)
            })
            if (member.optString("status") == "revoked") continue
            body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = if (sharedWrite) "Shared: read and write" else "Shared: read-only"
                isAllCaps = false
                setOnClickListener { updatePersonGrants(activity, dialog, key, MesaMembers.withSharedAccess(grants, !sharedWrite)) }
            })
            body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = if (remote) "Remote access on" else "Remote access off"
                isAllCaps = false
                setOnClickListener { updatePersonGrants(activity, dialog, key, MesaMembers.withRemoteAccess(grants, !remote)) }
            })
            body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                val extra = MesaMembers.assignedMachineIds(member).size
                text = if (extra == 0) "Machines this person can use" else "Machines this person can use ($extra extra)"
                isAllCaps = false
                setOnClickListener { chooseMachinesDialog(activity, dialog, member, snap.machines) }
            })
            body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Shared and private folder, per machine"
                isAllCaps = false
                setOnClickListener { machineFoldersDialog(activity, dialog, member, grants, snap.machines, mainId) }
            })
            body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Grant a folder"
                isAllCaps = false
                setOnClickListener { grantFolderDialog(activity, dialog, key, grants) }
            })
            body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Remove, keep folder"
                isAllCaps = false
                setOnClickListener { removePerson(activity, dialog, key, true) }
            })
            body.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Remove and delete folder"
                isAllCaps = false
                setOnClickListener { removePerson(activity, dialog, key, false) }
            })
        }
    }

    private fun chooseMainDeviceDialog(activity: Activity, parent: android.app.AlertDialog, machines: JSONArray, mainId: String) {
        val options = (0 until machines.length()).mapNotNull { machines.optJSONObject(it) }.filter {
            it.optString("networkRole") != "user" && it.optString("type") != "phone" && it.optString("machineId").isNotBlank()
        }
        if (options.isEmpty()) {
            toast(activity, "No computers to pick. Unlock your machine list first.")
            return
        }
        val names = options.map { it.optString("displayName").ifBlank { "Computer" } + if (it.optString("machineId") == mainId) " (main now)" else "" }.toTypedArray()
        var picked = options.indexOfFirst { it.optString("machineId") == mainId }.coerceAtLeast(0)
        android.app.AlertDialog.Builder(activity)
            .setTitle("Main device")
            .setSingleChoiceItems(names, picked) { _, which -> picked = which }
            .setPositiveButton("Set as main") { _, _ ->
                val chosen = options[picked]
                if (chosen.optString("machineId") == mainId) return@setPositiveButton
                android.app.AlertDialog.Builder(activity)
                    .setTitle("Make " + chosen.optString("displayName") + " the main device?")
                    .setMessage("The folders do not move from here. To move them there, or start with empty folders, open DriveBay on that computer: Settings, My devices, People.")
                    .setPositiveButton("Set main device") { _, _ ->
                        thread(name = "mesa-main-device") {
                            val config = loadConfig(activity) ?: return@thread
                            val token = freshToken(activity, config, false)
                            val result = if (token == null) MesaMembers.Result(false, error = "Sign in first.")
                            else MesaMembers.setMainDevice(config.cloudApi, token, chosen.optString("machineId"))
                            activity.runOnUiThread {
                                toast(activity, if (result.ok) chosen.optString("displayName") + " is now the main device." else result.error ?: "Could not change the main device.")
                                if (result.ok) {
                                    parent.dismiss()
                                    showMachines(activity)
                                }
                            }
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Shared and the person's private folder, on or off, for each machine they can use. Off only hides it. */
    private fun machineFoldersDialog(activity: Activity, parent: android.app.AlertDialog, member: JSONObject, grants: JSONArray, machines: JSONArray, mainId: String) {
        val usable = LinkedHashSet<String>()
        if (mainId.isNotBlank()) usable.add(mainId)
        val rows = member.optJSONArray("machines")
        if (rows != null) for (i in 0 until rows.length()) rows.optJSONObject(i)?.optString("machineId")?.takeIf { it.isNotBlank() }?.let { usable.add(it) }
        val hosts = (0 until machines.length()).mapNotNull { machines.optJSONObject(it) }.filter { it.optString("machineId") in usable && it.optString("type") != "phone" }
        if (hosts.isEmpty()) {
            toast(activity, "No machines to set yet.")
            return
        }
        val labels = mutableListOf<String>()
        val keys = mutableListOf<Pair<String, String>>()
        for (host in hosts) {
            val name = host.optString("displayName").ifBlank { "Computer" }
            for ((kind, text) in listOf("shared" to "Shared folder", "private" to "Their private folder")) {
                labels.add("$name: $text")
                keys.add(host.optString("machineId") to kind)
            }
        }
        val before = BooleanArray(keys.size) { MesaMembers.folderOn(grants, keys[it].first, keys[it].second) }
        val checked = before.copyOf()
        android.app.AlertDialog.Builder(activity)
            .setTitle("Folders for " + member.optString("email"))
            .setMessage("Turning a folder off hides it on that machine. Nothing is deleted.")
            .setMultiChoiceItems(labels.toTypedArray(), checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Save") { _, _ ->
                var next = grants
                for (i in keys.indices) if (checked[i] != before[i]) next = MesaMembers.withMachineFolder(next, keys[i].first, keys[i].second, checked[i])
                if (next !== grants) updatePersonGrants(activity, parent, member.optString("memberKey"), next)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** The person's own devices, as read-only information. They are where they sign in, never something to assign. */
    private fun theirDevicesText(member: JSONObject): String {
        val devices = member.optJSONArray("devices") ?: return ""
        val names = (0 until devices.length()).mapNotNull { devices.optJSONObject(it) }
            .joinToString(", ") { it.optString("displayName").ifBlank { "Device" } + " (" + it.optString("status") + ")" }
        return if (names.isBlank()) "" else "Their devices: $names. These are where they sign in, not machines you assign. "
    }

    private fun chooseMachinesDialog(activity: Activity, parent: android.app.AlertDialog, member: JSONObject, machines: JSONArray) {
        val options = MesaMembers.assignableMachines(machines, member)
        val approved = MesaMembers.approvedMachineIds(member)
        val approvedNames = (0 until machines.length()).mapNotNull { machines.optJSONObject(it) }
            .filter { it.optString("machineId") in approved }
            .joinToString(", ") { it.optString("displayName") }
        val key = member.optString("memberKey")
        val who = member.optString("email")
        if (options.isEmpty()) {
            android.app.AlertDialog.Builder(activity)
                .setTitle("Machines for $who")
                .setMessage("There are no other computers on your login to pick. Unlock your machine list first if it is locked.")
                .setPositiveButton(R.string.close, null)
                .show()
            return
        }
        val assigned = MesaMembers.assignedMachineIds(member)
        val checked = BooleanArray(options.size) { options[it].optString("machineId") in assigned }
        val names = options.map { it.optString("displayName").ifBlank { "Computer" } }.toTypedArray()
        android.app.AlertDialog.Builder(activity)
            .setTitle("Machines for $who")
            .setMessage(
                (if (approvedNames.isNotBlank()) "Already trusted where you approved them: $approvedNames. " else "") +
                    theirDevicesText(member) +
                    "Tick a computer to trust this person's devices there too, with the same folders. Untick to remove it on that computer's next request.",
            )
            .setMultiChoiceItems(names, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Save") { _, _ ->
                val ids = MesaMembers.chosenMachineIds(options, checked)
                thread(name = "mesa-assign") {
                    val config = loadConfig(activity) ?: return@thread
                    val token = freshToken(activity, config, false)
                    val result = if (token == null) MesaMembers.Result(false, error = "Sign in first.")
                    else MesaMembers.assignMachines(config.cloudApi, token, key, ids)
                    activity.runOnUiThread {
                        toast(activity, if (result.ok) "Saved. $who can use ${ids.length()} extra machine${if (ids.length() == 1) "" else "s"}." else result.error ?: "Could not save.")
                        if (result.ok) {
                            parent.dismiss()
                            showMachines(activity)
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun invitePersonDialog(activity: Activity, parent: android.app.AlertDialog) {
        val input = android.widget.EditText(activity).apply {
            hint = "friend@gmail.com"
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        android.app.AlertDialog.Builder(activity)
            .setTitle("Invite a person")
            .setMessage("They must sign in with this exact Google or Apple account, then enter the user join password and wait for your approval.")
            .setView(input)
            .setPositiveButton("Invite") { _, _ ->
                val email = input.text.toString().trim()
                if (email.isBlank()) return@setPositiveButton
                thread(name = "mesa-invite") {
                    val config = loadConfig(activity) ?: return@thread
                    val token = freshToken(activity, config, false)
                    val result = if (token == null) MesaMembers.Result(false, error = "Sign in first.")
                    else MesaMembers.invite(config.cloudApi, token, email)
                    activity.runOnUiThread {
                        toast(activity, if (result.ok) "Invited $email." else result.error ?: "Could not invite.")
                        if (result.ok) {
                            parent.dismiss()
                            showMachines(activity)
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun grantFolderDialog(activity: Activity, parent: android.app.AlertDialog, memberKey: String, grants: JSONArray) {
        val input = android.widget.EditText(activity).apply { hint = "Folder path on the computer" }
        android.app.AlertDialog.Builder(activity)
            .setTitle("Grant a folder")
            .setMessage("This starts as read-only. You can turn on write access later from this screen or from a computer.")
            .setView(input)
            .setPositiveButton("Grant read-only") { _, _ ->
                val path = input.text.toString().trim()
                if (path.isBlank()) return@setPositiveButton
                updatePersonGrants(activity, parent, memberKey, MesaMembers.addReadOnlyGrant(grants, path))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updatePersonGrants(activity: Activity, parent: android.app.AlertDialog, memberKey: String, grants: JSONArray) {
        thread(name = "mesa-grants") {
            val config = loadConfig(activity) ?: return@thread
            val token = freshToken(activity, config, false)
            val result = if (token == null) MesaMembers.Result(false, error = "Sign in first.")
            else MesaMembers.setGrants(config.cloudApi, token, memberKey, grants)
            activity.runOnUiThread {
                toast(activity, if (result.ok) "Access updated." else result.error ?: "Could not update access.")
                if (result.ok) {
                    parent.dismiss()
                    showMachines(activity)
                }
            }
        }
    }

    private fun removePerson(activity: Activity, parent: android.app.AlertDialog, memberKey: String, keepFolder: Boolean) {
        thread(name = "mesa-remove") {
            val config = loadConfig(activity) ?: return@thread
            val token = freshToken(activity, config, false)
            val result = if (token == null) MesaMembers.Result(false, error = "Sign in first.")
            else MesaMembers.remove(config.cloudApi, token, memberKey, keepFolder)
            activity.runOnUiThread {
                toast(activity, if (result.ok) (if (keepFolder) "Removed. Their folder was kept." else "Removed, and their folder was deleted.") else result.error ?: "Could not remove that person.")
                if (result.ok) {
                    parent.dismiss()
                    showMachines(activity)
                }
            }
        }
    }

    private fun connect(activity: Activity, machine: JSONObject) {
        if (MesaCloud.usesPublicInternet(machine)) {
            android.app.AlertDialog.Builder(activity)
                .setMessage(RISK)
                .setPositiveButton(R.string.mesa_connect_public) { _, _ -> askCode(activity, machine) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        askCode(activity, machine)
    }

    private fun askCode(activity: Activity, machine: JSONObject) {
        val input = android.widget.EditText(activity).apply { hint = activity.getString(R.string.mesa_code_hint) }
        android.app.AlertDialog.Builder(activity)
            .setTitle(machine.optString("displayName"))
            .setView(input)
            .setPositiveButton(R.string.mesa_connect) { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                openMachine(activity, machine, code)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openMachine(activity: Activity, machine: JSONObject, code: String) {
        val url = MesaCloud.connectionUrl(machine)
        if (url.isEmpty()) {
            toast(activity, "That machine has no Tailscale or LAN address.")
            return
        }
        thread(name = "mesa-connect") {
            val token = runCatching {
                if (machine.optString("type") == "phone") code else redeem(url, code, activity)
            }.getOrNull()
            if (token.isNullOrBlank()) {
                activity.runOnUiThread { toast(activity, "That machine refused the code.") }
                return@thread
            }
            val saved = runCatching {
                val vault = CredentialVault(activity)
                val id = machine.optString("machineId")
                vault.save("link-$id", token)
                vault.save("link-scope-$id", "shares")
                vault.save("link-url-$id", url.substringBefore("/dav").trimEnd('/'))
            }.isSuccess
            activity.runOnUiThread {
                if (!saved) toast(activity, "Paired, but this phone could not save the pairing. Try again.")
                else openDrives(activity, machine)
            }
        }
    }

    /** A saved token that is not known to be shared-folders-only opens the drives without asking again. */
    private fun hasOpenGrant(activity: Activity, machine: JSONObject): Boolean {
        val vault = CredentialVault(activity)
        val id = machine.optString("machineId")
        if (id.isBlank()) return false
        return MesaJoinUi.hasOpenGrant(vault.load("link-$id"), vault.load("link-scope-$id"))
    }

    /** Open a machine this phone already holds a grant for in the full-screen browser. */
    private fun openDrives(activity: Activity, machine: JSONObject) {
        if (MesaCloud.connectionUrl(machine).isEmpty()) {
            toast(activity, "That machine has no Tailscale or LAN address.")
            return
        }
        openExplorer(activity, machine)
    }

    /** Machines from the last directory load, so the explorer can copy between all of them. */
    @Volatile
    private var lastMachines: List<JSONObject> = emptyList()

    /** The explorer opens on [machine], or on this phone when null, with every granted machine as a copy target. */
    private fun openExplorer(activity: Activity, machine: JSONObject?) {
        val me = machineId(activity)
        val peers = (lastMachines + listOfNotNull(machine))
            .distinctBy { it.optString("machineId") }
            .filter { it.optString("machineId") != me &&
                    (it.optString("machineId") == machine?.optString("machineId") || hasOpenGrant(activity, it)) && MesaCloud.connectionUrl(it).isNotEmpty() }
        runCatching { LinkedBrowserActivity.launch(activity, machine, peers) }
            .onFailure { toast(activity, "Could not open the file browser.") }
    }

    private fun redeem(url: String, code: String, activity: Activity): String? {
        val origin = url.substringBefore("/dav").trimEnd('/')
        val body = JSONObject()
            .put("code", code)
            .put("machineId", machineId(activity))
            .put("displayName", android.os.Build.MODEL ?: "Phone")
            .toString()
        val text = post("$origin/api/link/redeem", body, null) ?: return null
        return runCatching { JSONObject(text).optString("token") }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun propfind(url: String, token: String): List<String> {
        // HttpURLConnection cannot send PROPFIND on Android (ProtocolException), so use DavClient.
        val auth = Base64.encodeToString("drivebay:$token".toByteArray(), Base64.NO_WRAP)
        val reply = DavClient.propfind(url, auth) ?: return emptyList()
        return if (reply.status == 207) runCatching { MesaCloud.shareNames(reply.body) }.getOrDefault(emptyList()) else emptyList()
    }

    private fun remoteAccessDialog(activity: Activity, machine: JSONObject) {
        // Remote access is a Pro or Elite feature. The computer that opens its port enforces it too.
        val edition = com.lordstryfe.drivebay.license.EditionPanel.currentEdition(activity)
        if (!edition.can("remote_access")) {
            com.lordstryfe.drivebay.license.EditionPanel.showUpgrade(activity, "remote_access")
            return
        }
        val token = CredentialVault(activity).load("link-" + machine.optString("machineId")).orEmpty()
        if (token.isBlank()) {
            toast(activity, "Pair this phone with that computer first.")
            return
        }
        val minutes = android.widget.Spinner(activity)
        minutes.adapter = android.widget.ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, listOf("15 minutes", "1 hour", "4 hours", if (edition.can("remote_24h")) "24 hours" else "24 hours (Elite)"))
        val mode = android.widget.Spinner(activity)
        mode.adapter = android.widget.ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, listOf("Read-only", "Read-and-write"))
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(TextView(activity).apply {
                text = "Turn this computer's regular internet access on from this phone, already on your Tailscale network. It turns itself off after the time you pick."
            })
            addView(minutes)
            addView(mode)
        }
        android.app.AlertDialog.Builder(activity)
            .setTitle("Remote access · " + machine.optString("displayName"))
            .setView(box)
            .setPositiveButton("Turn on") { _, _ ->
                val mins = intArrayOf(15, 60, 240, 1440)[minutes.selectedItemPosition]
                if (mins == 1440 && !edition.can("remote_24h")) {
                    com.lordstryfe.drivebay.license.EditionPanel.showUpgrade(activity, "remote_24h")
                    return@setPositiveButton
                }
                val access = if (mode.selectedItemPosition == 0) "ro" else "rw"
                setRemoteAccess(activity, machine, token, true, mins, access)
            }
            .setNeutralButton("Turn off") { _, _ -> setRemoteAccess(activity, machine, token, false, 15, "rw") }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun setRemoteAccess(activity: Activity, machine: JSONObject, token: String, enabled: Boolean, minutes: Int, mode: String) {
        val url = MesaCloud.connectionUrl(machine)
        if (url.isEmpty() || machine.optString("tailscaleHost").isBlank()) {
            toast(activity, "Turn remote access on from a device that is already on the Tailscale network.")
            return
        }
        thread(name = "mesa-remote-access") {
            val origin = java.net.URI(url).let { "${it.scheme}://${it.authority}" }
            val payload = org.json.JSONObject()
                .put("enabled", enabled)
                .put("minutes", minutes)
                .put("mode", mode)
                .put("machineId", machineId(activity))
                .put("displayName", android.os.Build.MODEL ?: "Phone")
            val text = postWithToken("$origin/api/link/remote-access", payload.toString(), token)
            val json = text?.let { runCatching { JSONObject(it) }.getOrNull() }
            activity.runOnUiThread {
                if (json != null && json.optBoolean("upgrade")) {
                    // The computer said its edition does not include this.
                    com.lordstryfe.drivebay.license.EditionPanel.showUpgrade(activity, json.optString("feature").ifBlank { "remote_access" })
                    return@runOnUiThread
                }
                if (json == null || json.optBoolean("ok") != true && !json.has("enabled")) {
                    toast(activity, json?.optString("error").takeUnless { it.isNullOrBlank() } ?: "That machine did not accept the change.")
                    return@runOnUiThread
                }
                if (json.optBoolean("enabled")) {
                    val countdown = json.optString("countdown")
                    val banner = json.optString("banner")
                    val title = json.optString("title").ifBlank {
                        "Unprotected port forward on — reachable from the internet, outside Tailscale"
                    }
                    val accessMode = json.optString("mode").ifBlank { mode }
                    val modeLabel = if (accessMode == "ro") "read-only" else "read-and-write"
                    android.app.AlertDialog.Builder(activity)
                        .setTitle(title)
                        .setMessage("$countdown left · $modeLabel. $banner")
                        .setPositiveButton(android.R.string.ok, null)
                        .setNeutralButton("Off now") { _, _ ->
                            setRemoteAccess(activity, machine, token, false, 15, "rw")
                        }
                        .show()
                } else {
                    toast(activity, "Unprotected port forward is off.")
                }
            }
        }
    }

    private fun postWithToken(url: String, body: String, token: String): String? {
        val connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $token")
            connectTimeout = 8000
            readTimeout = 8000
        }
        return try {
            connection.outputStream.use { it.write(body.toByteArray()) }
            val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
            stream?.bufferedReader()?.readText()
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    fun register(activity: Activity) {
        thread(name = "mesa-register") { registerBlocking(activity) }
    }

    /** Plain connection info until the list is locked, then an envelope sealed with the account key. */
    private fun registerBlocking(activity: Activity, known: Directory? = null) {
        val config = loadConfig(activity) ?: return
        val session = loadSession(activity) ?: return
        val share = PhoneShareStore(activity)
        val (tailscale, lan) = MesaCloud.classify(localAddresses())
        val body = MesaCloud.registration(
            machineId(activity),
            android.os.Build.MODEL ?: "Phone",
            tailscale,
            lan,
            PhoneShareService.PORT,
            publicKey(activity),
            Instant.now().toString(),
            share.hidden(),
            false,
            "",
        )
        val token = freshToken(activity, config, false) ?: return
        val directory = known ?: fetchDirectory(config, token, machineId(activity))
        val payload = if (directory?.locked == true) {
            val dek = loadDek(activity) ?: return
            runCatching { MesaVault.encryptDirectory(dek, body) }.getOrNull() ?: return
        } else {
            body
        }
        post(config.cloudApi + "/machines.php", payload.toString(), token)
        val dek = loadDek(activity)
        val listed = if (directory?.locked == true) {
            if (dek == null) JSONArray() else openLocked(dek, directory.machines)
        } else {
            directory?.machines ?: JSONArray()
        }
        MesaReciprocal.offerPending(activity, listed)
    }

    private fun refresh(activity: Activity, status: TextView) {
        val session = loadSession(activity)
        val signedIn = session != null
        status.text = if (!signedIn) {
            activity.getString(R.string.mesa_signed_out)
        } else {
            activity.getString(R.string.mesa_signed_in, session?.second)
        }
        val show = if (signedIn) View.GONE else View.VISIBLE
        activity.findViewById<View>(R.id.mesaGoogle).visibility = show
        activity.findViewById<View>(R.id.mesaApple).visibility = show
        activity.findViewById<View>(R.id.mesaEmail).visibility = show
        activity.findViewById<View>(R.id.mesaSignOut).visibility = if (signedIn) View.VISIBLE else View.GONE
        // Signed in: own devices come from the account, so the by-address form stays folded away.
        // Signed out: the form is the way in, so it opens. Only a change of state resets what the user chose.
        val box = activity.findViewById<View>(R.id.advancedBox)
        if (box.tag != signedIn) {
            box.tag = signedIn
            box.visibility = if (signedIn) View.GONE else View.VISIBLE
        }
        syncAdvancedLabel(activity)
    }

    private fun syncAdvancedLabel(activity: Activity) {
        val open = activity.findViewById<View>(R.id.advancedBox).visibility == View.VISIBLE
        activity.findViewById<MaterialButton>(R.id.advancedToggle).text =
            (if (open) "\u25BE " else "\u25B8 ") + activity.getString(R.string.add_by_address)
    }

    private fun clearSession(activity: Activity) {
        CredentialVault(activity).forget("mesa-refresh")
        CredentialVault(activity).forget(CACHE_KEY)
        activity.getSharedPreferences("drivebay_mesa", Activity.MODE_PRIVATE).edit()
            .remove("idToken")
            .remove("email")
            .apply()
    }

    private fun emailDialog(activity: Activity) {
        val config = loadConfig(activity)
        if (config == null || !config.ready) {
            toast(activity, "Add mesa-firebase.json on this phone. Drivebay keeps working without it.")
            return
        }
        val email = EditText(activity).apply {
            hint = "Email"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val password = EditText(activity).apply {
            hint = "Password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(email)
            addView(password)
        }
        android.app.AlertDialog.Builder(activity)
            .setTitle(R.string.mesa_email_title)
            .setMessage("The password is not saved on this phone. If this email already belongs to Google or Apple, use that button.")
            .setView(box)
            .setPositiveButton("Sign in") { _, _ ->
                val typed = password.text?.toString().orEmpty()
                password.setText("")
                runEmail(activity, config, "signIn", email.text?.toString().orEmpty(), typed)
            }
            .setNegativeButton("Create account") { _, _ ->
                val typed = password.text?.toString().orEmpty()
                password.setText("")
                runEmail(activity, config, "signUp", email.text?.toString().orEmpty(), typed)
            }
            .setNeutralButton("Reset password") { _, _ ->
                password.setText("")
                runEmail(activity, config, "reset", email.text?.toString().orEmpty(), "")
            }
            .show()
    }

    private fun runEmail(activity: Activity, config: MesaCloud.Config, action: String, email: String, password: String) {
        thread(name = "mesa-email") {
            val text = postAny(MesaCloud.emailAuthUrl(config, action), MesaCloud.emailAuthBody(action, email, password))
            val json = text?.let { runCatching { JSONObject(it) }.getOrNull() }
            val error = json?.optJSONObject("error")?.optString("message").orEmpty()
            activity.runOnUiThread {
                if (action == "reset") {
                    toast(activity, "If this email can receive mail from Mesa and Moon, a reset link is on its way.")
                    return@runOnUiThread
                }
                if (json == null || error.isNotBlank()) {
                    if (action == "signUp" && error.contains("EMAIL_EXISTS")) {
                        toast(activity, MesaCloud.providerConflictMessage(emptyList()))
                    } else if (error.contains("WEAK_PASSWORD")) {
                        toast(activity, "Use a password of at least 8 characters.")
                    } else {
                        toast(activity, "That email or password was not accepted.")
                    }
                    return@runOnUiThread
                }
                val session = MesaCloud.emailSession(json)
                if (session == null) {
                    toast(activity, "Mesa and Moon did not accept that sign-in.")
                } else {
                    saveSession(activity, session)
                    register(activity)
                    refresh(activity, activity.findViewById(R.id.mesaStatus))
                    toast(activity, "Signed in to Mesa and Moon")
                }
            }
        }
    }

    private fun loadConfig(activity: Activity): MesaCloud.Config? {
        val file = File(activity.filesDir, "mesa-firebase.json")
        val text = when {
            file.isFile -> file.readText()
            else -> runCatching { activity.assets.open("mesa-firebase.json").bufferedReader().readText() }.getOrNull()
        } ?: return null
        val parsed = MesaCloud.parseConfig(text) ?: return null
        return parsed.takeIf { it.ready }
    }

    private fun saveSession(activity: Activity, session: Triple<String, String, String>) {
        CredentialVault(activity).save("mesa-refresh", session.third)
        activity.getSharedPreferences("drivebay_mesa", Activity.MODE_PRIVATE).edit()
            .putString("idToken", session.first)
            .putString("email", session.second)
            .apply()
    }

    private val tokenLock = Any()

    /**
     * A Firebase ID token lives one hour. Use the saved refresh token to get a new one when the
     * saved one is old, or when force is true because the cloud refused it. Call off the main thread.
     * Returns null when there is no session or the sign-in can no longer be refreshed.
     */
    private fun freshToken(activity: Activity, config: MesaCloud.Config, force: Boolean): String? {
        synchronized(tokenLock) {
            val session = loadSession(activity) ?: return null
            if (!force && !MesaCloud.tokenStale(session.first, System.currentTimeMillis() / 1000)) return session.first
            val refresh = CredentialVault(activity).load("mesa-refresh").orEmpty()
            if (refresh.isBlank()) return null
            val connection = (URL(MesaCloud.refreshUrl(config)).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                connectTimeout = 8000
                readTimeout = 8000
            }
            return try {
                connection.outputStream.use { it.write(MesaCloud.refreshBody(refresh).toByteArray()) }
                val code = connection.responseCode
                if (code in 200..299) {
                    val text = connection.inputStream.bufferedReader().readText()
                    val next = MesaCloud.refreshedSession(JSONObject(text), session.second)
                    if (next == null) {
                        null
                    } else {
                        saveSession(activity, next)
                        next.first
                    }
                } else {
                    val text = connection.errorStream?.bufferedReader()?.readText().orEmpty()
                    val reason = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull().orEmpty()
                    // The account was disabled, deleted, or its sign-in was revoked. Refreshing can never work again.
                    if (reason.startsWith("TOKEN_EXPIRED") || reason.startsWith("INVALID_REFRESH_TOKEN") ||
                        reason.startsWith("USER_DISABLED") || reason.startsWith("USER_NOT_FOUND")) {
                        clearSession(activity)
                    }
                    null
                }
            } catch (_: Exception) {
                null
            } finally {
                connection.disconnect()
            }
        }
    }

    /** The signed-in account's email, or null when signed out. Safe on the main thread. */
    fun accountEmail(activity: Activity): String? = loadSession(activity)?.second

    /** A fresh Firebase ID token for account calls such as linking a license, or null when signed out. Call off the main thread. */
    fun accountToken(activity: Activity): String? {
        val config = loadConfig(activity) ?: return null
        return freshToken(activity, config, false)
    }

    private fun loadSession(activity: Activity): Pair<String, String>? {
        val prefs = activity.getSharedPreferences("drivebay_mesa", Activity.MODE_PRIVATE)
        val token = prefs.getString("idToken", "") ?: ""
        if (token.isBlank()) return null
        return token to (prefs.getString("email", "") ?: "")
    }

    fun machineId(activity: Activity): String {
        val prefs = activity.getSharedPreferences("drivebay_mesa", Activity.MODE_PRIVATE)
        val existing = prefs.getString("machineId", "") ?: ""
        if (existing.isNotBlank()) return existing
        val created = "phone-" + UUID.randomUUID().toString().replace("-", "").take(16)
        prefs.edit().putString("machineId", created).apply()
        return created
    }

    private fun publicKey(activity: Activity): String {
        val prefs = activity.getSharedPreferences("drivebay_mesa", Activity.MODE_PRIVATE)
        val existing = prefs.getString("publicKey", "") ?: ""
        if (existing.isNotBlank() && MachineKeys.looksLikePublicKey(existing) && !CredentialVault(activity).load("mesa-machine-private").isNullOrBlank()) {
            return existing
        }
        val created = MachineKeys.generate()
        CredentialVault(activity).save("mesa-machine-private", created.privateKey)
        prefs.edit().putString("publicKey", created.publicKey).apply()
        return created.publicKey
    }

    private fun localAddresses(): List<String> {
        val out = mutableListOf<String>()
        val nets = NetworkInterface.getNetworkInterfaces() ?: return out
        for (net in nets) {
            for (addr in net.inetAddresses) {
                if (addr.isLoopbackAddress) continue
                val host = addr.hostAddress?.substringBefore('%') ?: continue
                out.add(host)
            }
        }
        return out
    }

    private class Directory(val machines: JSONArray, val locked: Boolean, val wraps: JSONArray)

    private fun fetchDirectory(config: MesaCloud.Config, idToken: String, self: String): Directory? {
        val text = get(config.cloudApi + "/machines.php?self=" + self, idToken) ?: return null
        return runCatching {
            val json = JSONObject(text)
            Directory(
                json.optJSONArray("machines") ?: JSONArray(),
                json.optBoolean("locked", false),
                json.optJSONArray("wraps") ?: JSONArray(),
            )
        }.getOrNull()
    }

    /** Open each sealed record. A record this key cannot open is skipped, not fatal. */
    private fun openLocked(dek: ByteArray, machines: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until machines.length()) {
            val row = machines.optJSONObject(i) ?: continue
            if (row.optInt("envelopeVersion") == 2 && row.optString("ciphertext").isNotBlank()) {
                runCatching { MesaVault.decryptDirectory(dek, row) }.getOrNull()?.let { out.put(it) }
            } else {
                out.put(row)
            }
        }
        return out
    }

    private fun loadDek(activity: Activity): ByteArray? {
        val text = CredentialVault(activity).load("mesa-dek").orEmpty()
        if (text.isBlank()) return null
        return runCatching { MesaVault.fromB64(text) }.getOrNull()?.takeIf { it.size == 32 }
    }

    private fun saveDek(activity: Activity, dek: ByteArray) {
        CredentialVault(activity).save("mesa-dek", MesaVault.b64(dek))
    }

    private fun loadUjk(activity: Activity, ownerUid: String): ByteArray? {
        if (ownerUid.isBlank()) return null
        val text = CredentialVault(activity).load("mesa-ujk-$ownerUid").orEmpty()
        if (text.isBlank()) return null
        return runCatching { MesaVault.fromB64(text) }.getOrNull()?.takeIf { it.size == 32 }
    }

    private fun saveUjk(activity: Activity, ownerUid: String, ujk: ByteArray) {
        if (ownerUid.isBlank()) return
        CredentialVault(activity).save("mesa-ujk-$ownerUid", MesaVault.b64(ujk))
    }

    private fun askJoinPassword(activity: Activity, wraps: JSONArray, done: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "Join password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        android.app.AlertDialog.Builder(activity)
            .setTitle("Enter your join password")
            .setMessage("Your machine list is encrypted. The password is not saved. Only the key it opens stays on this phone.")
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                val typed = input.text?.toString().orEmpty()
                thread(name = "mesa-unlock") {
                    val dek = MesaJoin.unlockWithPassword(wraps, typed)
                    if (dek == null) {
                        activity.runOnUiThread { toast(activity, "That join password did not open your machine list.") }
                    } else {
                        saveDek(activity, dek)
                        registerBlocking(activity)
                        activity.runOnUiThread { done() }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun postJson(url: String, body: String): Pair<Int, String> {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            connectTimeout = 8000
            readTimeout = 8000
        }
        return try {
            connection.outputStream.use { it.write(body.toByteArray()) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            code to (stream?.bufferedReader()?.readText().orEmpty())
        } catch (_: Exception) {
            0 to ""
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Join a machine on this login: send the join password proof and a device-key signature,
     * then wait for a trusted device on that machine to approve. Only then does this phone get a token.
     */

    private fun approvePending(activity: Activity, request: JSONObject, machines: JSONArray, wraps: JSONArray) {
        val dek = loadDek(activity)
        if (dek == null) {
            askJoinPassword(activity, wraps) { approvePending(activity, request, machines, wraps) }
            return
        }
        val me = machineId(activity)
        val privateKey = CredentialVault(activity).load("mesa-machine-private").orEmpty()
        if (privateKey.isBlank()) {
            toast(activity, "This phone has no device key yet. Sign in again.")
            return
        }
        if (request.optBoolean("local")) {
            thread(name = "mesa-approve-local") {
                val error = MesaSponsor.approveLocal(request.optString("id"))
                activity.runOnUiThread {
                    toast(activity, error ?: ("Approved. " + request.optString("name").ifBlank { "That device" } + " can now join this phone."))
                    showMachines(activity)
                }
            }
            return
        }
        thread(name = "mesa-approve") {
            val hostUrl = request.optString("hostUrl")
            val hostId = request.optString("hostId")
            val token = CredentialVault(activity).load("link-$hostId").orEmpty()
            val joinerId = request.optString("fromId")
            val att = MesaSponsor.attestation(dek, privateKey, me, joinerId, request.optString("name"), request.optString("id"), hostId)
            val error = MesaSponsor.approveOnHost(hostUrl, token, request.optString("id"), att)
            if (error != null) {
                activity.runOnUiThread { toast(activity, error) }
                return@thread
            }
            var joiner = JSONObject().put("displayName", request.optString("name")).put("machineId", joinerId)
            for (i in 0 until machines.length()) {
                val row = machines.optJSONObject(i) ?: continue
                if (row.optString("machineId") == joinerId) joiner = row
            }
            MesaSponsor.grantToJoiner(activity, joiner, joinerId)
            activity.runOnUiThread {
                toast(activity, "Approved. " + (request.optString("name").ifBlank { "That machine" }) + " can now join.")
                showMachines(activity)
            }
        }
    }

    private fun denyPending(activity: Activity, request: JSONObject) {
        if (request.optBoolean("local")) {
            thread(name = "mesa-deny-local") {
                val error = MesaSponsor.denyLocal(request.optString("id"))
                activity.runOnUiThread {
                    toast(activity, error ?: "Denied.")
                    showMachines(activity)
                }
            }
            return
        }
        thread(name = "mesa-deny") {
            val hostUrl = request.optString("hostUrl")
            val hostId = request.optString("hostId")
            val token = CredentialVault(activity).load("link-$hostId").orEmpty()
            val error = MesaSponsor.denyOnHost(hostUrl, token, request.optString("id"))
            activity.runOnUiThread {
                toast(activity, error ?: "Denied.")
                showMachines(activity)
            }
        }
    }

    private fun askUserJoinPassword(activity: Activity, ownerUid: String, devicesDialog: android.app.AlertDialog) {
        val input = EditText(activity).apply {
            hint = "User join password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        android.app.AlertDialog.Builder(activity)
            .setTitle("Enter the user join password")
            .setMessage("This is the password the owner set for invited people. It is not the admin join password.")
            .setView(input)
            .setPositiveButton("Request to join") { _, _ ->
                val typed = input.text?.toString().orEmpty()
                thread(name = "mesa-user-join") { requestInvitedJoin(activity, ownerUid, typed, devicesDialog) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun requestInvitedJoin(activity: Activity, ownerUid: String, password: String, devicesDialog: android.app.AlertDialog) {
        val config = loadConfig(activity)
        val token = config?.let { freshToken(activity, it, false) }
        if (config == null || token == null) {
            activity.runOnUiThread { toast(activity, "Sign in to Mesa and Moon first.") }
            return
        }
        val accepted = MesaMembers.accept(config.cloudApi, token, ownerUid)
        if (!accepted.ok) {
            activity.runOnUiThread { toast(activity, accepted.error ?: "That account has not been invited.") }
            return
        }
        val people = MesaMembers.fetch(config.cloudApi, token).body
        val memberships = people?.optJSONArray("memberships") ?: JSONArray()
        var row: JSONObject? = null
        for (i in 0 until memberships.length()) {
            val item = memberships.optJSONObject(i) ?: continue
            if (item.optString("ownerUid") == ownerUid) row = item
        }
        if (row == null) {
            activity.runOnUiThread { toast(activity, "That invitation is no longer available.") }
            return
        }
        val wraps = row.optJSONArray("wraps") ?: JSONArray()
        if (wraps.length() == 0) {
            activity.runOnUiThread { toast(activity, "The owner has not set a user join password yet.") }
            return
        }
        val ujk = MesaMembers.unlockUserJoin(wraps, password)
        if (ujk == null) {
            activity.runOnUiThread { toast(activity, "That user join password did not match.") }
            return
        }
        saveUjk(activity, ownerUid, ujk)
        val member = row.optJSONObject("member") ?: JSONObject()
        val publicKey = publicKey(activity)
        val registered = MesaMembers.registerDevice(
            config.cloudApi,
            token,
            ownerUid,
            member.optString("memberKey"),
            machineId(activity),
            android.os.Build.MODEL ?: "Phone",
            publicKey,
            "phone",
        )
        if (!registered.ok) {
            activity.runOnUiThread { toast(activity, registered.error ?: "Could not register this phone.") }
            return
        }
        val machines = MesaMembers.openInvitedMachines(people, machineId(activity)) { id -> if (id == ownerUid) ujk else loadUjk(activity, id) }
        activity.runOnUiThread {
            devicesDialog.dismiss()
            if (machines.length() == 0) {
                toast(activity, "The user password is saved. Waiting for the owner's machines to appear, and for the owner to approve this phone.")
                showMachines(activity)
            } else {
                toast(activity, "Waiting for the owner to approve this join.")
                for (i in 0 until machines.length()) {
                    val machine = machines.optJSONObject(i) ?: continue
                    if (machine.optString("machineId") == machineId(activity)) continue
                    joinUserMachine(activity, machine)
                    break
                }
                if (machines.length() > 1) {
                    // Remaining machines are requested without an extra waiting dialog after the first.
                    for (i in 1 until machines.length()) {
                        val machine = machines.optJSONObject(i) ?: continue
                        if (machine.optString("machineId") == machineId(activity)) continue
                        thread(name = "mesa-user-join-more") { sendUserJoinRequest(activity, machine) }
                    }
                }
            }
        }
    }

    private fun sendUserJoinRequest(activity: Activity, machine: JSONObject): Triple<String, String, String>? {
        val url = MesaCloud.connectionUrl(machine)
        if (url.isEmpty()) return null
        val origin = url.substringBefore("/dav").trimEnd('/')
        val hostId = machine.optString("machineId")
        val me = machineId(activity)
        val privateKey = CredentialVault(activity).load("mesa-machine-private").orEmpty()
        val ujk = loadUjk(activity, machine.optString("ownerUid")) ?: return null
        if (privateKey.isBlank()) return null
        val secret = MesaJoin.newSecret()
        val request = runCatching {
            JSONObject()
                .put("machineId", me)
                .put("displayName", android.os.Build.MODEL ?: "Phone")
                .put("secret", secret)
                .put("proof", MesaJoin.userJoinProof(ujk, hostId, me, secret))
                .put("signature", MesaJoin.userJoinSignature(privateKey, hostId, me, secret))
                .put("role", "user")
                .put("userJoin", true)
                .put("email", loadSession(activity)?.second ?: "")
                .put("memberKey", machine.optString("memberKey"))
                .put("publicKey", publicKey(activity))
        }.getOrNull() ?: return null
        val (status, text) = postJson("$origin/api/link/request", request.toString())
        val asked = runCatching { JSONObject(text) }.getOrNull()
        val id = asked?.optString("id").orEmpty()
        if (status != 200 || id.isBlank()) return null
        CredentialVault(activity).save("link-pending-$hostId", id)
        CredentialVault(activity).save("link-pending-secret-$hostId", secret)
        CredentialVault(activity).save("link-url-$hostId", origin)
        return Triple(origin, id, secret)
    }

    private val autoJoinAsked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * For each machine the owner assigned this signed-in person to, send a user join request once this phone has been
     * approved somewhere. An assigned machine grants at once; the token is saved like any other approved join.
     * Nothing is sent for machines that are not assigned, and a refusal is just tried again later.
     */
    private fun autoJoinAssigned(activity: Activity, machines: List<JSONObject>, changed: () -> Unit) {
        val vault = CredentialVault(activity)
        val todo = machines.filter { row ->
            val id = row.optString("machineId")
            row.optString("networkRole") == "user" &&
                row.optBoolean("assignedToMe") &&
                row.optString("myDeviceStatus") == "approved" &&
                id.isNotBlank() &&
                vault.load("link-$id").isNullOrBlank() &&
                System.currentTimeMillis() - (autoJoinAsked[id] ?: 0L) > 60_000L
        }
        if (todo.isEmpty()) return
        thread(name = "mesa-auto-join") {
            var any = false
            for (machine in todo) {
                val id = machine.optString("machineId")
                autoJoinAsked[id] = System.currentTimeMillis()
                val asked = runCatching { sendUserJoinRequest(activity, machine) }.getOrNull() ?: continue
                val (origin, requestId, secret) = asked
                for (attempt in 0 until 4) {
                    val polled = postJson("$origin/api/link/poll", JSONObject().put("id", requestId).put("secret", secret).toString())
                    if (MesaJoinUi.pollStopMessage(polled.first, polled.second, machine.optString("displayName")) != null) {
                        vault.save("link-pending-$id", "")
                        vault.save("link-pending-secret-$id", "")
                        break
                    }
                    if (polled.first == 200) {
                        val answer = runCatching { JSONObject(polled.second) }.getOrNull()
                        val token = answer?.optString("token").orEmpty()
                        if (token.isNotBlank()) {
                            vault.save("link-$id", token)
                            vault.save("link-scope-$id", answer?.optString("scope")?.ifBlank { "user" } ?: "user")
                            vault.save("link-pending-$id", "")
                            any = true
                            break
                        }
                    }
                    Thread.sleep(1500)
                }
            }
            if (any) changed()
        }
    }

    private fun joinUserMachine(activity: Activity, machine: JSONObject) {
        val url = MesaCloud.connectionUrl(machine)
        if (url.isEmpty()) {
            toast(activity, "That machine has no Tailscale or LAN address.")
            return
        }
        val ownerUid = machine.optString("ownerUid")
        if (loadUjk(activity, ownerUid) == null) {
            toast(activity, "Enter the user join password first.")
            return
        }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val waiting = android.app.AlertDialog.Builder(activity)
            .setTitle(machine.optString("displayName"))
            .setMessage("Waiting for the owner to approve this phone on ${machine.optString("displayName")}. Open Drivebay Settings there, My devices, and tap Approve.")
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled.set(true) }
            .setCancelable(false)
            .show()
        thread(name = "mesa-user-join-host") {
            fun finish(message: String) = activity.runOnUiThread {
                waiting.dismiss()
                toast(activity, message)
            }
            val asked = sendUserJoinRequest(activity, machine)
            if (asked == null) {
                finish("That machine did not take the join request.")
                return@thread
            }
            val (origin, id, secret) = asked
            val deadline = System.currentTimeMillis() + 10 * 60 * 1000
            while (!cancelled.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(3000)
                val polled = postJson("$origin/api/link/poll", JSONObject().put("id", id).put("secret", secret).toString())
                val stopped = MesaJoinUi.pollStopMessage(polled.first, polled.second, machine.optString("displayName"))
                if (stopped != null) {
                    val hostId = machine.optString("machineId")
                    CredentialVault(activity).save("link-pending-$hostId", "")
                    CredentialVault(activity).save("link-pending-secret-$hostId", "")
                    finish(stopped)
                    activity.runOnUiThread { showMachines(activity) }
                    return@thread
                }
                if (polled.first == 200) {
                    val answer = runCatching { JSONObject(polled.second) }.getOrNull()
                    val token = answer?.optString("token").orEmpty()
                    if (token.isBlank()) continue
                    val hostId = machine.optString("machineId")
                    CredentialVault(activity).save("link-$hostId", token)
                    CredentialVault(activity).save("link-scope-$hostId", answer?.optString("scope")?.ifBlank { "user" } ?: "user")
                    CredentialVault(activity).save("link-pending-$hostId", "")
                    finish("Approved. You can open the folders you were granted on ${machine.optString("displayName")}.")
                    activity.runOnUiThread { showMachines(activity) }
                    return@thread
                }
            }
            if (!cancelled.get()) finish("Still waiting for the owner to approve this phone.")
            else activity.runOnUiThread { waiting.dismiss() }
        }
    }

    private fun joinMachine(activity: Activity, machine: JSONObject, wraps: JSONArray, onJoined: () -> Unit = {}) {
        val url = MesaCloud.connectionUrl(machine)
        if (url.isEmpty()) {
            toast(activity, "That machine has no Tailscale or LAN address.")
            return
        }
        val dek = loadDek(activity)
        if (dek == null) {
            askJoinPassword(activity, wraps) { joinMachine(activity, machine, wraps, onJoined) }
            return
        }
        val origin = url.substringBefore("/dav").trimEnd('/')
        val hostId = machine.optString("machineId")
        val me = machineId(activity)
        val privateKey = CredentialVault(activity).load("mesa-machine-private").orEmpty()
        if (privateKey.isBlank()) {
            toast(activity, "This phone has no device key yet. Sign in again.")
            return
        }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val waiting = android.app.AlertDialog.Builder(activity)
            .setTitle(machine.optString("displayName"))
            .setMessage("Connecting\u2026")
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled.set(true) }
            .setCancelable(false)
            .show()
        thread(name = "mesa-join") {
            fun finish(message: String) = activity.runOnUiThread {
                waiting.dismiss()
                toast(activity, message)
            }
            val secret = MesaJoin.newSecret()
            val request = runCatching {
                JSONObject()
                    .put("machineId", me)
                    .put("displayName", android.os.Build.MODEL ?: "Phone")
                    .put("secret", secret)
                    .put("proof", MesaJoin.proof(dek, hostId, me, secret))
                    .put("signature", MesaJoin.signature(privateKey, hostId, me, secret))
            }.getOrNull()
            if (request == null) {
                finish("Could not build the join request on this phone.")
                return@thread
            }
            val (status, text) = postJson("$origin/api/link/request", request.toString())
            val asked = runCatching { JSONObject(text) }.getOrNull()
            val id = asked?.optString("id").orEmpty()
            if (status != 200 || id.isBlank()) {
                finish(asked?.optString("error")?.takeIf { it.isNotBlank() } ?: "That machine did not take the join request.")
                return@thread
            }
            val needsApproval = MesaJoinUi.needsApprovalWait(asked)
            if (needsApproval && !cancelled.get()) {
                activity.runOnUiThread {
                    if (!cancelled.get() && waiting.isShowing) {
                        waiting.setMessage("Waiting for a trusted device on ${machine.optString("displayName")} to approve this phone. Open Drivebay Settings there, My devices, and tap Approve.")
                    }
                }
            }
            var firstPoll = true
            val deadline = System.currentTimeMillis() + 10 * 60 * 1000
            while (!cancelled.get() && System.currentTimeMillis() < deadline) {
                if (!firstPoll || needsApproval) Thread.sleep(3000)
                firstPoll = false
                if (cancelled.get()) break
                val polled = postJson("$origin/api/link/poll", JSONObject().put("id", id).put("secret", secret).toString())
                val stopped = MesaJoinUi.pollStopMessage(polled.first, polled.second, machine.optString("displayName"))
                if (stopped != null) {
                    finish(stopped)
                    activity.runOnUiThread { onJoined() }
                    return@thread
                }
                if (polled.first == 200) {
                    val answer = runCatching { JSONObject(polled.second) }.getOrNull()
                    val token = answer?.optString("token").orEmpty()
                    if (token.isBlank()) continue
                    val full = answer?.optString("scope") == "full"
                    runCatching {
                        val vault = CredentialVault(activity)
                        vault.save("link-" + hostId, token)
                        vault.save("link-scope-" + hostId, if (full) "full" else "shares")
                        vault.save("link-url-" + hostId, origin)
                    }
                    if (full) runCatching { MesaReciprocal.offerTo(activity, machine, token) }
                    activity.runOnUiThread {
                        waiting.dismiss()
                        onJoined()
                        toast(activity, if (full) "Trusted. Opening all drives on this machine." else "Connected. Shared folders only.")
                        if (full && MesaReciprocal.needsAllFiles(activity)) promptAllFiles(activity)
                        openDrives(activity, machine)
                    }
                    return@thread
                }
            }
            if (!cancelled.get()) finish("Nobody approved this phone in time. Ask again.")
        }
    }

    private fun postAny(url: String, body: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            connectTimeout = 8000
            readTimeout = 8000
        }
        return try {
            connection.outputStream.use { it.write(body.toByteArray()) }
            val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
            stream?.bufferedReader()?.readText()
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun post(url: String, body: String, bearer: String?): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (!bearer.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearer")
            connectTimeout = 8000
            readTimeout = 8000
        }
        return try {
            connection.outputStream.use { it.write(body.toByteArray()) }
            if (connection.responseCode !in 200..299) null else connection.inputStream.bufferedReader().readText()
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun get(url: String, bearer: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("Authorization", "Bearer $bearer")
            connectTimeout = 8000
            readTimeout = 8000
        }
        return try {
            if (connection.responseCode !in 200..299) null else connection.inputStream.bufferedReader().readText()
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun promptAllFiles(activity: Activity) {
        if (activity is MainActivity) {
            activity.requestLinkAllFiles()
            return
        }
        toast(activity, "Allow all-files access so trusted computers can open this phone's storage.")
    }

    private fun toast(activity: Activity, message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }
}
