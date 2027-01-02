<?php

/**
 * Invited users (members) on a DriveBay network.
 * The owner is the Firebase uid that invites. An invited person must sign in
 * with that exact Google or Apple (or later, email) account. Invited members
 * are always role=user. The user join-password wrap is stored apart from the
 * account DEK wraps, so that password can never unlock admin rights.
 */

function drivebay_clean_email($value) {
    $email = strtolower(trim(str_replace(array("\r", "\n", "\0"), '', (string) $value)));
    if ($email === '' || strlen($email) > 254 || !filter_var($email, FILTER_VALIDATE_EMAIL)) {
        return '';
    }
    return $email;
}

function drivebay_new_member_key() {
    return 'mbr_' . bin2hex(random_bytes(16));
}

function drivebay_member_now() {
    return gmdate('Y-m-d H:i:s');
}

function drivebay_allowed_member_provider($provider) {
    return in_array($provider, array('', 'google.com', 'apple.com', 'password'), true);
}

function drivebay_init_members_schema(PDO $pdo) {
    $driver = $pdo->getAttribute(PDO::ATTR_DRIVER_NAME);
    $sqlite = $driver === 'sqlite';
    $t = $sqlite ? 'TEXT' : 'VARCHAR(128)';
    $email = $sqlite ? 'TEXT' : 'VARCHAR(254)';
    $key = $sqlite ? 'TEXT' : 'VARCHAR(64)';
    $dt = $sqlite ? 'TEXT' : 'DATETIME';
    $i = $sqlite ? 'INTEGER' : 'INT';
    $long = $sqlite ? 'TEXT' : 'TEXT';

    $pdo->exec(
        "CREATE TABLE IF NOT EXISTS drivebay_members (
          owner_uid $t NOT NULL,
          member_key $key NOT NULL,
          email $email NOT NULL,
          member_uid $t NOT NULL DEFAULT '',
          provider $t NOT NULL DEFAULT '',
          role $t NOT NULL DEFAULT 'user',
          status $t NOT NULL DEFAULT 'invited',
          keep_folder $i NOT NULL DEFAULT 1,
          created_at $dt NOT NULL,
          accepted_at $dt,
          revoked_at $dt,
          PRIMARY KEY (owner_uid, member_key)
        )"
    );
    $pdo->exec(
        "CREATE TABLE IF NOT EXISTS drivebay_member_devices (
          owner_uid $t NOT NULL,
          member_key $key NOT NULL,
          machine_id $key NOT NULL,
          display_name $t NOT NULL DEFAULT '',
          machine_type $t NOT NULL DEFAULT 'pc',
          public_key $long NOT NULL DEFAULT '',
          role $t NOT NULL DEFAULT 'user',
          status $t NOT NULL DEFAULT 'pending',
          last_seen $dt NOT NULL,
          PRIMARY KEY (owner_uid, machine_id)
        )"
    );
    $pdo->exec(
        "CREATE TABLE IF NOT EXISTS drivebay_member_grants (
          owner_uid $t NOT NULL,
          member_key $key NOT NULL,
          machine_id $key NOT NULL DEFAULT '*',
          path $long NOT NULL,
          kind $t NOT NULL DEFAULT 'custom',
          access $t NOT NULL DEFAULT 'ro',
          remote_access $i NOT NULL DEFAULT 0,
          PRIMARY KEY (owner_uid, member_key, machine_id, path)
        )"
    );
    // Which of the owner's machines a member's devices may use. 'approved' rows are written by the machine that
    // approved the member's device (informational, locked in the UI). 'assigned' rows are the owner's choice:
    // that machine accepts the member's registered devices without a second approval.
    $pdo->exec(
        "CREATE TABLE IF NOT EXISTS drivebay_member_machines (
          owner_uid $t NOT NULL,
          member_key $key NOT NULL,
          machine_id $key NOT NULL,
          source $t NOT NULL DEFAULT 'assigned',
          created_at $dt NOT NULL,
          PRIMARY KEY (owner_uid, member_key, machine_id)
        )"
    );
    // The owner's main device: hosts the Shared folder and each person's private folder. Computers only.
    $pdo->exec(
        "CREATE TABLE IF NOT EXISTS drivebay_network_settings (
          owner_uid $t NOT NULL,
          main_machine_id $key NOT NULL,
          updated_at $dt NOT NULL,
          PRIMARY KEY (owner_uid)
        )"
    );
    $pdo->exec(
        "CREATE TABLE IF NOT EXISTS drivebay_user_join_wraps (
          owner_uid $t NOT NULL,
          wrap_id $key NOT NULL,
          kind $t NOT NULL,
          alg $t NOT NULL,
          wrapped_key $long NOT NULL,
          nonce $t NOT NULL,
          salt $t NOT NULL DEFAULT '',
          params $long NOT NULL,
          created_at $dt NOT NULL,
          PRIMARY KEY (owner_uid, wrap_id)
        )"
    );
    $pdo->exec(
        "CREATE TABLE IF NOT EXISTS drivebay_member_directory (
          owner_uid $t NOT NULL,
          machine_id $key NOT NULL,
          ciphertext $long NOT NULL,
          nonce $t NOT NULL,
          envelope_version $i NOT NULL DEFAULT 2,
          last_seen $dt NOT NULL,
          PRIMARY KEY (owner_uid, machine_id)
        )"
    );

    if ($sqlite) {
        $pdo->exec('CREATE UNIQUE INDEX IF NOT EXISTS drivebay_members_email ON drivebay_members (owner_uid, email)');
        $pdo->exec('CREATE INDEX IF NOT EXISTS drivebay_members_uid ON drivebay_members (member_uid)');
        return;
    }
    try {
        $pdo->exec('CREATE UNIQUE INDEX drivebay_members_email ON drivebay_members (owner_uid, email)');
    } catch (Exception $e) {
        /* already exists */
    }
    try {
        $pdo->exec('CREATE INDEX drivebay_members_uid ON drivebay_members (member_uid)');
    } catch (Exception $e) {
        /* already exists */
    }
}

function drivebay_default_member_grants() {
    return array(
        array('machineId' => '*', 'path' => 'shared', 'kind' => 'shared', 'access' => 'ro', 'remoteAccess' => 0),
        array('machineId' => '*', 'path' => 'private', 'kind' => 'private', 'access' => 'rw', 'remoteAccess' => 0),
    );
}

function drivebay_token_email($user) {
    return drivebay_clean_email(isset($user['email']) ? $user['email'] : '');
}

function drivebay_token_provider($user) {
    if (function_exists('drivebay_firebase_sign_in_provider')) {
        return drivebay_firebase_sign_in_provider($user);
    }
    $firebase = isset($user['firebase']) && is_array($user['firebase']) ? $user['firebase'] : array();
    return isset($firebase['sign_in_provider']) ? (string) $firebase['sign_in_provider'] : '';
}

function drivebay_table_exists(PDO $pdo, $name) {
    $driver = $pdo->getAttribute(PDO::ATTR_DRIVER_NAME);
    if ($driver === 'sqlite') {
        $stmt = $pdo->prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?");
        $stmt->execute(array($name));
        return (bool) $stmt->fetchColumn();
    }
    $stmt = $pdo->prepare('SHOW TABLES LIKE ?');
    $stmt->execute(array($name));
    return (bool) $stmt->fetchColumn();
}

function drivebay_network_linked_license_limit($ownerUid) {
    try {
        $file = __DIR__ . '/license_accounts.php';
        if (!is_file($file)) {
            return null;
        }
        require_once $file;
        return drivebay_license_device_limit_for_uid($ownerUid);
    } catch (Throwable $err) {
        return null;
    }
}

/**
 * 0 means unlimited. Owner and lifetime codes, or a configured unlimited uid,
 * have no cap. Pro is 3, Elite is 15, Enterprise starts at 25. User devices
 * count toward the same cap as the owner's own machines.
 */
function drivebay_network_device_limit(PDO $pdo, $ownerUid) {
    $config = function_exists('drivebay_config') ? drivebay_config() : array();
    if (!empty($config['unlimited_uids']) && in_array($ownerUid, (array) $config['unlimited_uids'], true)) {
        return 0;
    }
    // The live license store: a license the owner linked to their account (license_accounts in license.sqlite).
    // null means nothing is linked or licensing is not set up here, so the older table below still applies.
    $linked = drivebay_network_linked_license_limit($ownerUid);
    if ($linked !== null) {
        return $linked;
    }
    if (!drivebay_table_exists($pdo, 'drivebay_licenses')) {
        return 0;
    }
    try {
        $stmt = $pdo->prepare(
            "SELECT seats, edition, kind, devices_unlimited FROM drivebay_licenses
             WHERE uid = ? AND (revoked IS NULL OR revoked = 0) ORDER BY updated_at DESC LIMIT 1"
        );
        $stmt->execute(array($ownerUid));
        $row = $stmt->fetch();
        if (!$row) {
            return 0;
        }
        if (!empty($row['devices_unlimited'])) {
            return 0;
        }
        $kind = strtolower((string) ($row['kind'] ?? ''));
        $edition = strtolower((string) ($row['edition'] ?? ''));
        if (in_array($kind, array('owner', 'lifetime'), true) || in_array($edition, array('owner', 'lifetime'), true)) {
            return 0;
        }
        $seats = isset($row['seats']) ? (int) $row['seats'] : 0;
        if ($seats >= 65535) {
            return 0;
        }
        if ($seats > 0) {
            return $seats;
        }
        if ($edition === 'pro') {
            return 3;
        }
        if ($edition === 'elite') {
            return 15;
        }
        if ($edition === 'enterprise') {
            return 25;
        }
        return 0;
    } catch (Exception $e) {
        return 0;
    }
}

function drivebay_network_device_count(PDO $pdo, $ownerUid) {
    $owner = 0;
    if (drivebay_table_exists($pdo, 'drivebay_machines')) {
        $stmt = $pdo->prepare('SELECT COUNT(*) FROM drivebay_machines WHERE uid = ?');
        $stmt->execute(array($ownerUid));
        $owner = (int) $stmt->fetchColumn();
    }
    $stmt = $pdo->prepare("SELECT COUNT(*) FROM drivebay_member_devices WHERE owner_uid = ? AND status != 'revoked'");
    $stmt->execute(array($ownerUid));
    return $owner + (int) $stmt->fetchColumn();
}

function drivebay_machine_already_counted(PDO $pdo, $ownerUid, $machineId) {
    if ($machineId === '') {
        return false;
    }
    if (drivebay_table_exists($pdo, 'drivebay_machines')) {
        $stmt = $pdo->prepare('SELECT 1 FROM drivebay_machines WHERE uid = ? AND machine_id = ?');
        $stmt->execute(array($ownerUid, $machineId));
        if ($stmt->fetchColumn()) {
            return true;
        }
    }
    $stmt = $pdo->prepare("SELECT 1 FROM drivebay_member_devices WHERE owner_uid = ? AND machine_id = ? AND status != 'revoked'");
    $stmt->execute(array($ownerUid, $machineId));
    return (bool) $stmt->fetchColumn();
}

function drivebay_can_add_device(PDO $pdo, $ownerUid, $machineId = '') {
    $limit = drivebay_network_device_limit($pdo, $ownerUid);
    if ($limit <= 0) {
        return array('ok' => true, 'limit' => 0, 'count' => drivebay_network_device_count($pdo, $ownerUid));
    }
    if ($machineId !== '' && drivebay_machine_already_counted($pdo, $ownerUid, $machineId)) {
        return array('ok' => true, 'limit' => $limit, 'count' => drivebay_network_device_count($pdo, $ownerUid));
    }
    $count = drivebay_network_device_count($pdo, $ownerUid);
    if ($count >= $limit) {
        return array(
            'ok' => false,
            'limit' => $limit,
            'count' => $count,
            'error' => 'This plan is already using all ' . $limit . ' devices, including invited users.',
        );
    }
    return array('ok' => true, 'limit' => $limit, 'count' => $count);
}

function drivebay_insert_default_grants(PDO $pdo, $ownerUid, $memberKey) {
    $nowGrants = drivebay_list_grants($pdo, $ownerUid, $memberKey);
    if (count($nowGrants) > 0) {
        return;
    }
    foreach (drivebay_default_member_grants() as $grant) {
        drivebay_upsert_grant($pdo, $ownerUid, $memberKey, $grant);
    }
}

function drivebay_upsert_grant(PDO $pdo, $ownerUid, $memberKey, $grant) {
    $machineId = isset($grant['machineId']) ? trim((string) $grant['machineId']) : '*';
    if ($machineId === '') {
        $machineId = '*';
    }
    if ($machineId !== '*' && !preg_match('/^[A-Za-z0-9_-]{8,64}$/', $machineId)) {
        return false;
    }
    $path = trim(str_replace(array("\r", "\n", "\0"), '', (string) ($grant['path'] ?? '')));
    if ($path === '' || strlen($path) > 4000) {
        return false;
    }
    $kind = (string) ($grant['kind'] ?? 'custom');
    if (!in_array($kind, array('shared', 'private', 'custom', 'drive'), true)) {
        $kind = 'custom';
    }
    if ($path === 'shared') {
        $kind = 'shared';
    }
    if ($path === 'private') {
        $kind = 'private';
    }
    $access = (($grant['access'] ?? 'ro') === 'rw') ? 'rw' : 'ro';
    if (($grant['access'] ?? '') === 'none') {
        // "Off on this machine": only the Shared or private folder, and only for one machine. Nothing is deleted.
        if ($machineId === '*' || ($kind !== 'shared' && $kind !== 'private')) {
            return false;
        }
        $access = 'none';
    }
    if ($kind === 'shared' && !isset($grant['access'])) {
        $access = 'ro';
    }
    if ($kind === 'private' && !isset($grant['access'])) {
        $access = 'rw';
    }
    $remote = !empty($grant['remoteAccess']) ? 1 : 0;
    $driver = $pdo->getAttribute(PDO::ATTR_DRIVER_NAME);
    $values = array($ownerUid, $memberKey, $machineId, $path, $kind, $access, $remote);
    if ($driver === 'sqlite') {
        $stmt = $pdo->prepare(
            'INSERT INTO drivebay_member_grants (owner_uid, member_key, machine_id, path, kind, access, remote_access)
             VALUES (?, ?, ?, ?, ?, ?, ?)
             ON CONFLICT(owner_uid, member_key, machine_id, path) DO UPDATE SET
              kind = excluded.kind, access = excluded.access, remote_access = excluded.remote_access'
        );
    } else {
        $stmt = $pdo->prepare(
            'INSERT INTO drivebay_member_grants (owner_uid, member_key, machine_id, path, kind, access, remote_access)
             VALUES (?, ?, ?, ?, ?, ?, ?)
             ON DUPLICATE KEY UPDATE kind = VALUES(kind), access = VALUES(access), remote_access = VALUES(remote_access)'
        );
    }
    $stmt->execute($values);
    return true;
}

function drivebay_list_grants(PDO $pdo, $ownerUid, $memberKey) {
    $stmt = $pdo->prepare(
        'SELECT machine_id, path, kind, access, remote_access FROM drivebay_member_grants
         WHERE owner_uid = ? AND member_key = ? ORDER BY kind, path'
    );
    $stmt->execute(array($ownerUid, $memberKey));
    $out = array();
    foreach ($stmt->fetchAll() as $row) {
        $out[] = array(
            'machineId' => $row['machine_id'],
            'path' => $row['path'],
            'kind' => $row['kind'],
            'access' => $row['access'] === 'rw' ? 'rw' : ($row['access'] === 'none' ? 'none' : 'ro'),
            'remoteAccess' => ((int) $row['remote_access']) === 1,
        );
    }
    return $out;
}

function drivebay_replace_grants(PDO $pdo, $ownerUid, $memberKey, $grants) {
    $stmt = $pdo->prepare('DELETE FROM drivebay_member_grants WHERE owner_uid = ? AND member_key = ?');
    $stmt->execute(array($ownerUid, $memberKey));
    $ok = true;
    foreach ($grants as $grant) {
        if (!drivebay_upsert_grant($pdo, $ownerUid, $memberKey, $grant)) {
            $ok = false;
        }
    }
    return $ok;
}

function drivebay_member_row_out($row, $grants = array(), $devices = array(), $machines = array()) {
    return array(
        'memberKey' => $row['member_key'],
        'email' => $row['email'],
        'memberUid' => $row['member_uid'],
        'provider' => $row['provider'],
        'role' => 'user',
        'status' => $row['status'],
        'keepFolder' => ((int) $row['keep_folder']) === 1,
        'createdAt' => $row['created_at'],
        'acceptedAt' => $row['accepted_at'],
        'revokedAt' => $row['revoked_at'],
        'grants' => $grants,
        'devices' => $devices,
        'machines' => $machines,
    );
}

function drivebay_list_member_devices(PDO $pdo, $ownerUid, $memberKey = null) {
    if ($memberKey) {
        $stmt = $pdo->prepare(
            'SELECT member_key, machine_id, display_name, machine_type, public_key, role, status, last_seen
             FROM drivebay_member_devices WHERE owner_uid = ? AND member_key = ? ORDER BY display_name, machine_id'
        );
        $stmt->execute(array($ownerUid, $memberKey));
    } else {
        $stmt = $pdo->prepare(
            'SELECT member_key, machine_id, display_name, machine_type, public_key, role, status, last_seen
             FROM drivebay_member_devices WHERE owner_uid = ? ORDER BY display_name, machine_id'
        );
        $stmt->execute(array($ownerUid));
    }
    $out = array();
    foreach ($stmt->fetchAll() as $row) {
        $out[] = array(
            'memberKey' => $row['member_key'],
            'machineId' => $row['machine_id'],
            'displayName' => $row['display_name'],
            'type' => $row['machine_type'],
            'publicKey' => $row['public_key'],
            'role' => 'user',
            'status' => $row['status'],
            'lastSeen' => $row['last_seen'],
        );
    }
    return $out;
}

function drivebay_list_member_machines(PDO $pdo, $ownerUid, $memberKey) {
    $stmt = $pdo->prepare(
        'SELECT machine_id, source FROM drivebay_member_machines WHERE owner_uid = ? AND member_key = ? ORDER BY machine_id'
    );
    $stmt->execute(array($ownerUid, $memberKey));
    $out = array();
    foreach ($stmt->fetchAll() as $row) {
        $out[] = array(
            'machineId' => $row['machine_id'],
            'source' => $row['source'] === 'approved' ? 'approved' : 'assigned',
        );
    }
    return $out;
}

/** Machine ids this owner has signed in (their own login). Only these can be assigned. */
/** True for phones and tablets. Those are places a person signs in from, never hosts. */
function drivebay_is_phone_type($type) {
    return (bool) preg_match('/phone|android|ios|ipad|tablet|mobile/i', (string) $type);
}

/**
 * The owner's main device. Stored choice first (only while it is still one of their computers). Otherwise the
 * computer that approved the earliest person, otherwise the first computer by name. Never a phone.
 * @return array{machineId: string, explicit: bool}
 */
function drivebay_main_device(PDO $pdo, $ownerUid) {
    $hosts = drivebay_owner_machine_ids($pdo, $ownerUid);
    $stmt = $pdo->prepare('SELECT main_machine_id FROM drivebay_network_settings WHERE owner_uid = ?');
    $stmt->execute(array($ownerUid));
    $stored = (string) $stmt->fetchColumn();
    if ($stored !== '' && isset($hosts[$stored])) {
        return array('machineId' => $stored, 'explicit' => true);
    }
    $stmt = $pdo->prepare("SELECT machine_id FROM drivebay_member_machines WHERE owner_uid = ? AND source = 'approved' ORDER BY created_at ASC, machine_id ASC");
    $stmt->execute(array($ownerUid));
    foreach ($stmt->fetchAll() as $row) {
        if (isset($hosts[$row['machine_id']])) {
            return array('machineId' => $row['machine_id'], 'explicit' => false);
        }
    }
    if ($hosts) {
        $names = array();
        if (drivebay_table_exists($pdo, 'drivebay_machines')) {
            $stmt = $pdo->prepare('SELECT machine_id, display_name FROM drivebay_machines WHERE uid = ? ORDER BY display_name ASC, machine_id ASC');
            $stmt->execute(array($ownerUid));
            foreach ($stmt->fetchAll() as $row) {
                if (isset($hosts[$row['machine_id']])) {
                    return array('machineId' => $row['machine_id'], 'explicit' => false);
                }
            }
        }
        $ids = array_keys($hosts);
        sort($ids);
        return array('machineId' => $ids[0], 'explicit' => false);
    }
    return array('machineId' => '', 'explicit' => false);
}

/** Owner picks the main device. Only one of their own computers; a phone or a person's device is refused. */
function drivebay_set_main_device(PDO $pdo, $ownerUid, $machineId) {
    $machineId = trim((string) $machineId);
    $hosts = drivebay_owner_machine_ids($pdo, $ownerUid);
    if (!preg_match('/^[A-Za-z0-9_-]{8,64}$/', $machineId) || !isset($hosts[$machineId])) {
        return array('ok' => false, 'error' => 'The main device must be one of your own computers. A phone cannot be the main device.');
    }
    $pdo->prepare('DELETE FROM drivebay_network_settings WHERE owner_uid = ?')->execute(array($ownerUid));
    $pdo->prepare('INSERT INTO drivebay_network_settings (owner_uid, main_machine_id, updated_at) VALUES (?, ?, ?)')
        ->execute(array($ownerUid, $machineId, drivebay_member_now()));
    return array('ok' => true, 'mainDevice' => drivebay_main_device($pdo, $ownerUid));
}

/**
 * What a host or a person sees for one member's machines: the stored rows, with the main device shown as
 * source 'main' (trusted by default there). The stored rows are unchanged.
 */
function drivebay_member_machines_view(PDO $pdo, $ownerUid, $memberKey) {
    $rows = drivebay_list_member_machines($pdo, $ownerUid, $memberKey);
    $main = drivebay_main_device($pdo, $ownerUid);
    if ($main['machineId'] === '') {
        return $rows;
    }
    $out = array();
    foreach ($rows as $row) {
        if ($row['machineId'] !== $main['machineId']) {
            $out[] = $row;
        }
    }
    $out[] = array('machineId' => $main['machineId'], 'source' => 'main');
    return $out;
}

function drivebay_owner_machine_ids(PDO $pdo, $ownerUid) {
    $ids = array();
    if (drivebay_table_exists($pdo, 'drivebay_machines')) {
        $stmt = $pdo->prepare('SELECT machine_id, machine_type FROM drivebay_machines WHERE uid = ?');
        $stmt->execute(array($ownerUid));
        foreach ($stmt->fetchAll() as $row) {
            // Only host computers can be assigned. A phone is somewhere a person signs in from, not a host.
            if (drivebay_is_phone_type($row['machine_type'])) {
                continue;
            }
            $ids[$row['machine_id']] = true;
        }
    }
    // Never a person's own devices (this person's or anyone else's invited on this network).
    $stmt = $pdo->prepare('SELECT machine_id FROM drivebay_member_devices WHERE owner_uid = ?');
    $stmt->execute(array($ownerUid));
    foreach ($stmt->fetchAll() as $row) {
        unset($ids[$row['machine_id']]);
    }
    return $ids;
}

/**
 * Owner picks the extra machines a member's devices may use. The machine that approved them stays
 * (source 'approved') and cannot be changed here. An empty list returns to the default.
 */
function drivebay_set_member_machines(PDO $pdo, $ownerUid, $memberKey, $machineIds) {
    $member = drivebay_find_member($pdo, $ownerUid, $memberKey);
    if (!$member) {
        return array('ok' => false, 'error' => 'That person is not on this network.');
    }
    if ($member['status'] === 'revoked') {
        return array('ok' => false, 'error' => 'That person was removed.');
    }
    if (!is_array($machineIds) || count($machineIds) > 200) {
        return array('ok' => false, 'error' => 'Pick machines from your list.');
    }
    $own = drivebay_owner_machine_ids($pdo, $ownerUid);
    $want = array();
    foreach ($machineIds as $id) {
        $id = trim((string) $id);
        if (!preg_match('/^[A-Za-z0-9_-]{8,64}$/', $id) || !isset($own[$id])) {
            return array('ok' => false, 'error' => 'Pick only your own computers. Phones and invited people\'s devices cannot be assigned.');
        }
        $want[$id] = true;
    }
    $existing = drivebay_list_member_machines($pdo, $ownerUid, $memberKey);
    $approved = array();
    foreach ($existing as $row) {
        if ($row['source'] === 'approved') {
            $approved[$row['machineId']] = true;
        }
    }
    $pdo->prepare("DELETE FROM drivebay_member_machines WHERE owner_uid = ? AND member_key = ? AND source = 'assigned'")
        ->execute(array($ownerUid, $memberKey));
    $mainId = drivebay_main_device($pdo, $ownerUid)['machineId'];
    foreach (array_keys($want) as $id) {
        if (isset($approved[$id]) || $id === $mainId) {
            continue; // already trusted there (approved, or the main device); nothing to add
        }
        $pdo->prepare("INSERT INTO drivebay_member_machines (owner_uid, member_key, machine_id, source, created_at) VALUES (?, ?, ?, 'assigned', ?)")
            ->execute(array($ownerUid, $memberKey, $id, drivebay_member_now()));
    }
    return array('ok' => true, 'machines' => drivebay_list_member_machines($pdo, $ownerUid, $memberKey));
}

/** The approving machine tells the cloud it trusts this member's device. Informational; never grants access elsewhere. */
function drivebay_note_member_machine($pdo, $ownerUid, $memberKey, $machineId, $approved) {
    $member = drivebay_find_member($pdo, $ownerUid, $memberKey);
    if (!$member) {
        return array('ok' => false, 'error' => 'That person is not on this network.');
    }
    $machineId = trim((string) $machineId);
    if (!preg_match('/^[A-Za-z0-9_-]{8,64}$/', $machineId)) {
        return array('ok' => false, 'error' => 'Machine id is invalid.');
    }
    if ($approved) {
        $stmt = $pdo->prepare('SELECT source FROM drivebay_member_machines WHERE owner_uid = ? AND member_key = ? AND machine_id = ?');
        $stmt->execute(array($ownerUid, $memberKey, $machineId));
        if (!$stmt->fetchColumn()) {
            $pdo->prepare("INSERT INTO drivebay_member_machines (owner_uid, member_key, machine_id, source, created_at) VALUES (?, ?, ?, 'approved', ?)")
                ->execute(array($ownerUid, $memberKey, $machineId, drivebay_member_now()));
        }
    } else {
        $pdo->prepare("DELETE FROM drivebay_member_machines WHERE owner_uid = ? AND member_key = ? AND machine_id = ? AND source = 'approved'")
            ->execute(array($ownerUid, $memberKey, $machineId));
    }
    return array('ok' => true, 'machines' => drivebay_list_member_machines($pdo, $ownerUid, $memberKey));
}

function drivebay_find_member(PDO $pdo, $ownerUid, $memberKey) {
    $stmt = $pdo->prepare('SELECT * FROM drivebay_members WHERE owner_uid = ? AND member_key = ?');
    $stmt->execute(array($ownerUid, $memberKey));
    $row = $stmt->fetch();
    return $row ?: null;
}

function drivebay_find_member_by_email(PDO $pdo, $ownerUid, $email) {
    $email = drivebay_clean_email($email);
    if ($email === '') {
        return null;
    }
    $stmt = $pdo->prepare('SELECT * FROM drivebay_members WHERE owner_uid = ? AND email = ?');
    $stmt->execute(array($ownerUid, $email));
    $row = $stmt->fetch();
    return $row ?: null;
}

function drivebay_memberships_for_user(PDO $pdo, $uid, $email) {
    $email = drivebay_clean_email($email);
    $rows = array();
    if ($uid !== '') {
        $stmt = $pdo->prepare("SELECT * FROM drivebay_members WHERE member_uid = ? AND status != 'revoked'");
        $stmt->execute(array($uid));
        $rows = array_merge($rows, $stmt->fetchAll());
    }
    if ($email !== '') {
        $stmt = $pdo->prepare("SELECT * FROM drivebay_members WHERE email = ? AND status != 'revoked'");
        $stmt->execute(array($email));
        foreach ($stmt->fetchAll() as $row) {
            $dup = false;
            foreach ($rows as $have) {
                if ($have['owner_uid'] === $row['owner_uid'] && $have['member_key'] === $row['member_key']) {
                    $dup = true;
                    break;
                }
            }
            if (!$dup) {
                $rows[] = $row;
            }
        }
    }
    return $rows;
}

function drivebay_invite_member(PDO $pdo, $ownerUid, $email, $provider = '') {
    $email = drivebay_clean_email($email);
    if ($email === '') {
        return array('ok' => false, 'error' => 'Enter a valid email address.');
    }
    $provider = (string) $provider;
    if (!drivebay_allowed_member_provider($provider)) {
        return array('ok' => false, 'error' => 'That sign-in provider is not supported.');
    }
    $existing = drivebay_find_member_by_email($pdo, $ownerUid, $email);
    if ($existing) {
        if ($existing['status'] === 'revoked') {
            $stmt = $pdo->prepare(
                "UPDATE drivebay_members SET status = 'invited', provider = ?, role = 'user', revoked_at = NULL, member_uid = CASE WHEN member_uid = '' THEN member_uid ELSE member_uid END WHERE owner_uid = ? AND member_key = ?"
            );
            $stmt->execute(array($provider, $ownerUid, $existing['member_key']));
            drivebay_insert_default_grants($pdo, $ownerUid, $existing['member_key']);
            $existing = drivebay_find_member($pdo, $ownerUid, $existing['member_key']);
            return array('ok' => true, 'member' => drivebay_member_row_out($existing, drivebay_list_grants($pdo, $ownerUid, $existing['member_key'])));
        }
        return array('ok' => true, 'already' => true, 'member' => drivebay_member_row_out($existing, drivebay_list_grants($pdo, $ownerUid, $existing['member_key'])));
    }
    $key = drivebay_new_member_key();
    $stmt = $pdo->prepare(
        "INSERT INTO drivebay_members (owner_uid, member_key, email, member_uid, provider, role, status, keep_folder, created_at)
         VALUES (?, ?, ?, '', ?, 'user', 'invited', 1, ?)"
    );
    $stmt->execute(array($ownerUid, $key, $email, $provider, drivebay_member_now()));
    drivebay_insert_default_grants($pdo, $ownerUid, $key);
    $row = drivebay_find_member($pdo, $ownerUid, $key);
    return array('ok' => true, 'member' => drivebay_member_row_out($row, drivebay_list_grants($pdo, $ownerUid, $key)));
}

function drivebay_accept_invite(PDO $pdo, $user, $ownerUid = '') {
    $uid = (string) ($user['sub'] ?? '');
    $email = drivebay_token_email($user);
    $provider = drivebay_token_provider($user);
    if ($uid === '' || $email === '') {
        return array('ok' => false, 'error' => 'Sign in with the invited Google or Apple account first.');
    }
    $rows = drivebay_memberships_for_user($pdo, '', $email);
    if ($ownerUid !== '') {
        $rows = array_values(array_filter($rows, function ($row) use ($ownerUid) {
            return $row['owner_uid'] === $ownerUid;
        }));
    }
    if (!$rows) {
        return array('ok' => false, 'error' => 'That account has not been invited.');
    }
    $accepted = array();
    foreach ($rows as $row) {
        if ($row['email'] !== $email) {
            continue;
        }
        if ($row['provider'] !== '' && $provider !== '' && $row['provider'] !== $provider) {
            return array('ok' => false, 'error' => 'Sign in with the invited ' . ($row['provider'] === 'apple.com' ? 'Apple' : 'Google') . ' account.');
        }
        $stmt = $pdo->prepare(
            "UPDATE drivebay_members SET member_uid = ?, status = 'active', accepted_at = ?, role = 'user'
             WHERE owner_uid = ? AND member_key = ? AND status != 'revoked'"
        );
        $stmt->execute(array($uid, drivebay_member_now(), $row['owner_uid'], $row['member_key']));
        $fresh = drivebay_find_member($pdo, $row['owner_uid'], $row['member_key']);
        $accepted[] = array(
            'ownerUid' => $row['owner_uid'],
            'member' => drivebay_member_row_out($fresh, drivebay_list_grants($pdo, $row['owner_uid'], $row['member_key'])),
        );
    }
    if (!$accepted) {
        return array('ok' => false, 'error' => 'That account has not been invited.');
    }
    return array('ok' => true, 'memberships' => $accepted);
}

function drivebay_register_member_device(PDO $pdo, $user, $input) {
    $uid = (string) ($user['sub'] ?? '');
    $email = drivebay_token_email($user);
    $ownerUid = isset($input['ownerUid']) ? trim((string) $input['ownerUid']) : '';
    $memberKey = isset($input['memberKey']) ? trim((string) $input['memberKey']) : '';
    $machineId = isset($input['machineId']) ? trim((string) $input['machineId']) : '';
    if (!preg_match('/^[A-Za-z0-9_-]{8,64}$/', $machineId)) {
        return array('ok' => false, 'error' => 'Machine id is invalid.');
    }
    $rows = drivebay_memberships_for_user($pdo, $uid, $email);
    $member = null;
    foreach ($rows as $row) {
        if ($row['status'] === 'revoked') {
            continue;
        }
        if ($row['owner_uid'] === $uid) {
            continue; // never a member of your own network
        }
        if ($ownerUid !== '' && $row['owner_uid'] !== $ownerUid) {
            continue;
        }
        if ($memberKey !== '' && $row['member_key'] !== $memberKey) {
            continue;
        }
        if ($row['member_uid'] !== '' && $row['member_uid'] !== $uid) {
            continue;
        }
        $member = $row;
        break;
    }
    if (!$member) {
        return array('ok' => false, 'error' => 'That account has not been invited, or the invite is not active.');
    }
    if ($member['status'] !== 'active') {
        $accepted = drivebay_accept_invite($pdo, $user, $member['owner_uid']);
        if (empty($accepted['ok'])) {
            return $accepted;
        }
        $member = drivebay_find_member($pdo, $member['owner_uid'], $member['member_key']);
    }
    $ownerUid = $member['owner_uid'];
    $memberKey = $member['member_key'];
    $cap = drivebay_can_add_device($pdo, $ownerUid, $machineId);
    if (empty($cap['ok'])) {
        return $cap;
    }
    $display = trim(str_replace(array("\r", "\n", "\0"), ' ', (string) ($input['displayName'] ?? 'Device')));
    if ($display === '' || strlen($display) > 80) {
        $display = 'Device';
    }
    $type = (string) ($input['type'] ?? 'pc');
    if (!in_array($type, array('pc', 'mac', 'linux', 'phone'), true)) {
        $type = 'pc';
    }
    $publicKey = trim((string) ($input['publicKey'] ?? ''));
    if (strlen($publicKey) < 16 || strlen($publicKey) > 4096) {
        return array('ok' => false, 'error' => 'This device did not send a device key. Update DriveBay, sign in again, and retry.');
    }
    $driver = $pdo->getAttribute(PDO::ATTR_DRIVER_NAME);
    $values = array($ownerUid, $memberKey, $machineId, $display, $type, $publicKey, 'user', 'pending', drivebay_member_now());
    if ($driver === 'sqlite') {
        $stmt = $pdo->prepare(
            "INSERT INTO drivebay_member_devices
              (owner_uid, member_key, machine_id, display_name, machine_type, public_key, role, status, last_seen)
             VALUES (?, ?, ?, ?, ?, ?, 'user', ?, ?)
             ON CONFLICT(owner_uid, machine_id) DO UPDATE SET
              member_key = excluded.member_key,
              display_name = excluded.display_name,
              machine_type = excluded.machine_type,
              public_key = excluded.public_key,
              role = 'user',
              status = CASE WHEN drivebay_member_devices.status = 'approved' THEN 'approved' ELSE excluded.status END,
              last_seen = excluded.last_seen"
        );
        $stmt->execute(array($ownerUid, $memberKey, $machineId, $display, $type, $publicKey, 'pending', drivebay_member_now()));
    } else {
        $stmt = $pdo->prepare(
            "INSERT INTO drivebay_member_devices
              (owner_uid, member_key, machine_id, display_name, machine_type, public_key, role, status, last_seen)
             VALUES (?, ?, ?, ?, ?, ?, 'user', ?, ?)
             ON DUPLICATE KEY UPDATE
              member_key = VALUES(member_key),
              display_name = VALUES(display_name),
              machine_type = VALUES(machine_type),
              public_key = VALUES(public_key),
              role = 'user',
              status = IF(status = 'approved', 'approved', VALUES(status)),
              last_seen = VALUES(last_seen)"
        );
        $stmt->execute(array($ownerUid, $memberKey, $machineId, $display, $type, $publicKey, 'pending', drivebay_member_now()));
    }
    return array(
        'ok' => true,
        'role' => 'user',
        'ownerUid' => $ownerUid,
        'memberKey' => $memberKey,
        'machineId' => $machineId,
        'status' => 'pending',
    );
}

function drivebay_set_device_status(PDO $pdo, $ownerUid, $machineId, $status) {
    if (!in_array($status, array('pending', 'approved', 'revoked'), true)) {
        return array('ok' => false, 'error' => 'That device status is invalid.');
    }
    $stmt = $pdo->prepare(
        "UPDATE drivebay_member_devices SET status = ?, role = 'user' WHERE owner_uid = ? AND machine_id = ?"
    );
    $stmt->execute(array($status, $ownerUid, $machineId));
    return array('ok' => true);
}

function drivebay_remove_member(PDO $pdo, $ownerUid, $memberKey, $keepFolder = true) {
    $row = drivebay_find_member($pdo, $ownerUid, $memberKey);
    if (!$row) {
        return array('ok' => false, 'error' => 'That person is not on this network.');
    }
    $keep = $keepFolder ? 1 : 0;
    $stmt = $pdo->prepare(
        "UPDATE drivebay_members SET status = 'revoked', revoked_at = ?, keep_folder = ?, role = 'user'
         WHERE owner_uid = ? AND member_key = ?"
    );
    $stmt->execute(array(drivebay_member_now(), $keep, $ownerUid, $memberKey));
    $pdo->prepare("UPDATE drivebay_member_devices SET status = 'revoked' WHERE owner_uid = ? AND member_key = ?")
        ->execute(array($ownerUid, $memberKey));
    $pdo->prepare('DELETE FROM drivebay_member_machines WHERE owner_uid = ? AND member_key = ?')
        ->execute(array($ownerUid, $memberKey));
    return array('ok' => true, 'keepFolder' => $keep === 1, 'memberKey' => $memberKey);
}

function drivebay_sanitize_user_join_wrap($input) {
    if (!is_array($input)) {
        return null;
    }
    $wrapId = isset($input['wrapId']) ? trim((string) $input['wrapId']) : '';
    if (!preg_match('/^[A-Za-z0-9._-]{8,64}$/', $wrapId)) {
        return null;
    }
    $kind = (string) ($input['kind'] ?? '');
    if (!in_array($kind, array('passphrase', 'dek'), true)) {
        return null;
    }
    $alg = trim((string) ($input['alg'] ?? ''));
    $wrapped = trim((string) ($input['wrappedKey'] ?? $input['wrappedDek'] ?? ''));
    $nonce = trim((string) ($input['nonce'] ?? ''));
    $salt = trim((string) ($input['salt'] ?? ''));
    if ($alg === '' || strlen($alg) > 64 || strlen($wrapped) < 24 || strlen($wrapped) > 8192 || strlen($nonce) < 8 || strlen($nonce) > 64) {
        return null;
    }
    $params = $input['params'] ?? array();
    if (is_array($params)) {
        $params = json_encode($params);
    }
    return array(
        'wrapId' => $wrapId,
        'kind' => $kind,
        'alg' => $alg,
        'wrappedKey' => $wrapped,
        'nonce' => $nonce,
        'salt' => $salt,
        'params' => (string) $params,
    );
}

function drivebay_save_user_join_wraps(PDO $pdo, $ownerUid, $wraps) {
    $clean = array();
    foreach ($wraps as $item) {
        $row = drivebay_sanitize_user_join_wrap($item);
        if ($row === null) {
            return array('ok' => false, 'error' => 'That user join-password record is invalid.');
        }
        $clean[] = $row;
    }
    if (!$clean) {
        return array('ok' => false, 'error' => 'Set a user join password first.');
    }
    $pdo->prepare('DELETE FROM drivebay_user_join_wraps WHERE owner_uid = ?')->execute(array($ownerUid));
    $stmt = $pdo->prepare(
        'INSERT INTO drivebay_user_join_wraps (owner_uid, wrap_id, kind, alg, wrapped_key, nonce, salt, params, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)'
    );
    foreach ($clean as $row) {
        $stmt->execute(array($ownerUid, $row['wrapId'], $row['kind'], $row['alg'], $row['wrappedKey'], $row['nonce'], $row['salt'], $row['params'], drivebay_member_now()));
    }
    return array('ok' => true);
}

function drivebay_list_user_join_wraps(PDO $pdo, $ownerUid, $kinds = null) {
    $stmt = $pdo->prepare(
        'SELECT wrap_id, kind, alg, wrapped_key, nonce, salt, params, created_at FROM drivebay_user_join_wraps WHERE owner_uid = ?'
    );
    $stmt->execute(array($ownerUid));
    $out = array();
    foreach ($stmt->fetchAll() as $row) {
        if (is_array($kinds) && !in_array($row['kind'], $kinds, true)) {
            continue;
        }
        $params = json_decode($row['params'], true);
        $out[] = array(
            'wrapId' => $row['wrap_id'],
            'kind' => $row['kind'],
            'alg' => $row['alg'],
            'wrappedKey' => $row['wrapped_key'],
            'nonce' => $row['nonce'],
            'salt' => $row['salt'],
            'params' => is_array($params) ? $params : new stdClass(),
        );
    }
    return $out;
}

function drivebay_save_member_directory(PDO $pdo, $ownerUid, $envelopes) {
    foreach ($envelopes as $item) {
        $machineId = isset($item['machineId']) ? trim((string) $item['machineId']) : '';
        $ciphertext = trim((string) ($item['ciphertext'] ?? ''));
        $nonce = trim((string) ($item['nonce'] ?? ''));
        $version = isset($item['envelopeVersion']) ? (int) $item['envelopeVersion'] : 2;
        $seen = strtotime((string) ($item['lastSeen'] ?? 'now'));
        if (!preg_match('/^[A-Za-z0-9_-]{8,64}$/', $machineId) || $version !== 2 || strlen($ciphertext) < 24 || strlen($nonce) < 8) {
            return array('ok' => false, 'error' => 'That member directory record is invalid.');
        }
        if ($seen === false) {
            $seen = time();
        }
        $when = gmdate('Y-m-d H:i:s', $seen);
        $driver = $pdo->getAttribute(PDO::ATTR_DRIVER_NAME);
        $values = array($ownerUid, $machineId, $ciphertext, $nonce, 2, $when);
        if ($driver === 'sqlite') {
            $stmt = $pdo->prepare(
                'INSERT INTO drivebay_member_directory (owner_uid, machine_id, ciphertext, nonce, envelope_version, last_seen)
                 VALUES (?, ?, ?, ?, ?, ?)
                 ON CONFLICT(owner_uid, machine_id) DO UPDATE SET
                  ciphertext = excluded.ciphertext, nonce = excluded.nonce,
                  envelope_version = excluded.envelope_version, last_seen = excluded.last_seen'
            );
        } else {
            $stmt = $pdo->prepare(
                'INSERT INTO drivebay_member_directory (owner_uid, machine_id, ciphertext, nonce, envelope_version, last_seen)
                 VALUES (?, ?, ?, ?, ?, ?)
                 ON DUPLICATE KEY UPDATE ciphertext = VALUES(ciphertext), nonce = VALUES(nonce),
                  envelope_version = VALUES(envelope_version), last_seen = VALUES(last_seen)'
            );
        }
        $stmt->execute($values);
    }
    return array('ok' => true);
}

function drivebay_list_member_directory(PDO $pdo, $ownerUid) {
    $stmt = $pdo->prepare(
        'SELECT machine_id, ciphertext, nonce, envelope_version, last_seen FROM drivebay_member_directory WHERE owner_uid = ?'
    );
    $stmt->execute(array($ownerUid));
    $out = array();
    foreach ($stmt->fetchAll() as $row) {
        $out[] = array(
            'machineId' => $row['machine_id'],
            'ciphertext' => $row['ciphertext'],
            'nonce' => $row['nonce'],
            'envelopeVersion' => (int) $row['envelope_version'],
            'lastSeen' => $row['last_seen'],
        );
    }
    return $out;
}

function drivebay_lookup_membership(PDO $pdo, $ownerUid, $input) {
    $email = drivebay_clean_email($input['email'] ?? '');
    $memberUid = trim((string) ($input['memberUid'] ?? ''));
    $memberKey = trim((string) ($input['memberKey'] ?? ''));
    $machineId = trim((string) ($input['machineId'] ?? ''));
    $row = null;
    if ($memberKey !== '') {
        $row = drivebay_find_member($pdo, $ownerUid, $memberKey);
    }
    if (!$row && $email !== '') {
        $row = drivebay_find_member_by_email($pdo, $ownerUid, $email);
    }
    if (!$row && $memberUid !== '') {
        $stmt = $pdo->prepare("SELECT * FROM drivebay_members WHERE owner_uid = ? AND member_uid = ? AND status != 'revoked'");
        $stmt->execute(array($ownerUid, $memberUid));
        $row = $stmt->fetch() ?: null;
    }
    if (!$row || $row['status'] === 'revoked') {
        return array('ok' => false, 'error' => 'That account has not been invited.');
    }
    $device = null;
    if ($machineId !== '') {
        $stmt = $pdo->prepare(
            'SELECT * FROM drivebay_member_devices WHERE owner_uid = ? AND machine_id = ?'
        );
        $stmt->execute(array($ownerUid, $machineId));
        $device = $stmt->fetch() ?: null;
    }
    return array(
        'ok' => true,
        'role' => 'user',
        'member' => drivebay_member_row_out($row, drivebay_list_grants($pdo, $ownerUid, $row['member_key']), array(), drivebay_member_machines_view($pdo, $ownerUid, $row['member_key'])),
        'machines' => drivebay_member_machines_view($pdo, $ownerUid, $row['member_key']),
        'mainMachineId' => drivebay_main_device($pdo, $ownerUid)['machineId'],
        'device' => $device ? array(
            'machineId' => $device['machine_id'],
            'memberKey' => $device['member_key'],
            'publicKey' => $device['public_key'],
            'status' => $device['status'],
            'role' => 'user',
            'displayName' => $device['display_name'],
        ) : null,
    );
}

function drivebay_owner_people(PDO $pdo, $ownerUid) {
    $stmt = $pdo->prepare('SELECT * FROM drivebay_members WHERE owner_uid = ? ORDER BY email');
    $stmt->execute(array($ownerUid));
    $members = array();
    foreach ($stmt->fetchAll() as $row) {
        $members[] = drivebay_member_row_out(
            $row,
            drivebay_list_grants($pdo, $ownerUid, $row['member_key']),
            drivebay_list_member_devices($pdo, $ownerUid, $row['member_key']),
            drivebay_member_machines_view($pdo, $ownerUid, $row['member_key'])
        );
    }
    $limit = drivebay_network_device_limit($pdo, $ownerUid);
    $count = drivebay_network_device_count($pdo, $ownerUid);
    $wraps = drivebay_list_user_join_wraps($pdo, $ownerUid);
    return array(
        'role' => 'owner',
        'members' => $members,
        'userJoinSet' => count($wraps) > 0,
        'wraps' => $wraps,
        'directory' => drivebay_list_member_directory($pdo, $ownerUid),
        'deviceCount' => $count,
        'deviceLimit' => $limit,
        'mainDevice' => drivebay_main_device($pdo, $ownerUid),
    );
}

function drivebay_member_people(PDO $pdo, $user) {
    $uid = (string) ($user['sub'] ?? '');
    $email = drivebay_token_email($user);
    $rows = drivebay_memberships_for_user($pdo, $uid, $email);
    $memberships = array();
    foreach ($rows as $row) {
        if ($row['email'] !== $email && $row['member_uid'] !== $uid) {
            continue;
        }
        $memberships[] = array(
            'ownerUid' => $row['owner_uid'],
            'member' => drivebay_member_row_out($row, drivebay_list_grants($pdo, $row['owner_uid'], $row['member_key']), drivebay_list_member_devices($pdo, $row['owner_uid'], $row['member_key']), drivebay_member_machines_view($pdo, $row['owner_uid'], $row['member_key'])),
            'wraps' => drivebay_list_user_join_wraps($pdo, $row['owner_uid'], array('passphrase')),
            'directory' => $row['status'] === 'active' ? drivebay_list_member_directory($pdo, $row['owner_uid']) : array(),
        );
    }
    return array(
        'role' => 'user',
        'email' => $email,
        'memberships' => $memberships,
    );
}

/**
 * JSON API used by api/members.php and by tests. $user is a verified Firebase payload.
 * @return array{status:int, body:array}
 */
function drivebay_members_handle(PDO $pdo, $user, $method, $body = array(), $query = array()) {
    drivebay_init_members_schema($pdo);
    $uid = (string) ($user['sub'] ?? '');
    if ($uid === '') {
        return array('status' => 401, 'body' => array('error' => 'Sign in required.'));
    }
    $method = strtoupper((string) $method);
    $action = isset($body['action']) ? (string) $body['action'] : (isset($query['action']) ? (string) $query['action'] : '');

    if ($method === 'GET' || $action === 'list') {
        $owner = drivebay_owner_people($pdo, $uid);
        $asMember = drivebay_member_people($pdo, $user);
        return array('status' => 200, 'body' => array_merge($owner, array('memberships' => $asMember['memberships'])));
    }

    if ($method !== 'POST') {
        return array('status' => 405, 'body' => array('error' => 'Method not allowed.'));
    }

    if ($action === 'invite') {
        $own = drivebay_token_email($user);
        if ($own !== '' && drivebay_clean_email($body['email'] ?? '') === $own) {
            return array('status' => 400, 'body' => array('ok' => false, 'error' => 'That is your own account. Invite someone else, or sign in on the other device with this account.'));
        }
        $result = drivebay_invite_member($pdo, $uid, $body['email'] ?? '', $body['provider'] ?? '');
        if (!empty($result['ok'])) {
            // The computer that sends the first invite becomes the main device, unless one was chosen already.
            $from = trim((string) ($body['machineId'] ?? ''));
            $stmt = $pdo->prepare('SELECT 1 FROM drivebay_network_settings WHERE owner_uid = ?');
            $stmt->execute(array($uid));
            if ($from !== '' && !$stmt->fetchColumn()) {
                drivebay_set_main_device($pdo, $uid, $from);
            }
            $result['mainDevice'] = drivebay_main_device($pdo, $uid);
        }
        return array('status' => !empty($result['ok']) ? 200 : 400, 'body' => $result);
    }
    if ($action === 'set-main-device') {
        $result = drivebay_set_main_device($pdo, $uid, $body['machineId'] ?? '');
        return array('status' => !empty($result['ok']) ? 200 : 400, 'body' => $result);
    }
    if ($action === 'accept') {
        $result = drivebay_accept_invite($pdo, $user, isset($body['ownerUid']) ? (string) $body['ownerUid'] : '');
        return array('status' => !empty($result['ok']) ? 200 : 400, 'body' => $result);
    }
    if ($action === 'register-device') {
        $result = drivebay_register_member_device($pdo, $user, $body);
        return array('status' => !empty($result['ok']) ? 200 : (isset($result['limit']) && empty($result['ok']) ? 403 : 400), 'body' => $result);
    }
    if ($action === 'set-user-join') {
        $wraps = isset($body['wraps']) && is_array($body['wraps']) ? $body['wraps'] : array();
        $result = drivebay_save_user_join_wraps($pdo, $uid, $wraps);
        return array('status' => !empty($result['ok']) ? 200 : 400, 'body' => $result);
    }
    if ($action === 'set-grants') {
        $memberKey = trim((string) ($body['memberKey'] ?? ''));
        $member = drivebay_find_member($pdo, $uid, $memberKey);
        if (!$member) {
            return array('status' => 404, 'body' => array('ok' => false, 'error' => 'That person is not on this network.'));
        }
        $grants = isset($body['grants']) && is_array($body['grants']) ? $body['grants'] : array();
        if (!drivebay_replace_grants($pdo, $uid, $memberKey, $grants)) {
            return array('status' => 400, 'body' => array('ok' => false, 'error' => 'One of those folder grants is invalid.'));
        }
        return array('status' => 200, 'body' => array('ok' => true, 'grants' => drivebay_list_grants($pdo, $uid, $memberKey)));
    }
    if ($action === 'set-member-machines') {
        $result = drivebay_set_member_machines($pdo, $uid, trim((string) ($body['memberKey'] ?? '')), $body['machineIds'] ?? null);
        return array('status' => !empty($result['ok']) ? 200 : 400, 'body' => $result);
    }
    if ($action === 'note-machine-approved' || $action === 'note-machine-forgotten') {
        $result = drivebay_note_member_machine($pdo, $uid, trim((string) ($body['memberKey'] ?? '')), $body['machineId'] ?? '', $action === 'note-machine-approved');
        return array('status' => !empty($result['ok']) ? 200 : 400, 'body' => $result);
    }
    if ($action === 'remove') {
        $result = drivebay_remove_member($pdo, $uid, trim((string) ($body['memberKey'] ?? '')), !isset($body['keepFolder']) || $body['keepFolder'] !== false && $body['keepFolder'] !== 0 && $body['keepFolder'] !== '0');
        return array('status' => !empty($result['ok']) ? 200 : 404, 'body' => $result);
    }
    if ($action === 'approve-device' || $action === 'revoke-device') {
        $machineId = trim((string) ($body['machineId'] ?? ''));
        $status = $action === 'approve-device' ? 'approved' : 'revoked';
        $stmt = $pdo->prepare('SELECT 1 FROM drivebay_member_devices WHERE owner_uid = ? AND machine_id = ?');
        $stmt->execute(array($uid, $machineId));
        if (!$stmt->fetchColumn()) {
            return array('status' => 404, 'body' => array('ok' => false, 'error' => 'That device is not on this network.'));
        }
        return array('status' => 200, 'body' => drivebay_set_device_status($pdo, $uid, $machineId, $status));
    }
    if ($action === 'directory') {
        $envelopes = isset($body['envelopes']) && is_array($body['envelopes']) ? $body['envelopes'] : array();
        $result = drivebay_save_member_directory($pdo, $uid, $envelopes);
        return array('status' => !empty($result['ok']) ? 200 : 400, 'body' => $result);
    }
    if ($action === 'membership') {
        $result = drivebay_lookup_membership($pdo, $uid, $body);
        return array('status' => !empty($result['ok']) ? 200 : 404, 'body' => $result);
    }
    return array('status' => 400, 'body' => array('error' => 'Unknown action.'));
}
