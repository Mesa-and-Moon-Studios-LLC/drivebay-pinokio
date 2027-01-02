<?php

/**
 * License to account (Firebase uid) links.
 *
 * A license is still minted, signed and activated per device exactly as before. This adds an optional,
 * explicit link from a license id to the Firebase uid that proved it owns the code or key. Once linked,
 * any device signed in to that account can activate the license without typing the code again, and the
 * cloud API's device cap (members.php) reads the owner's edition from the same record.
 *
 * Nothing is linked by guessing. A link is made only when the signed-in person presents the purchase
 * code or license key (see drivebay_license_link), or an admin links a license id by hand.
 * Tables here are additive (CREATE TABLE IF NOT EXISTS) and never touch the existing license rows.
 */

require_once __DIR__ . '/license_store.php';

function drivebay_license_accounts_schema(PDO $pdo) {
    $pdo->exec(
        "CREATE TABLE IF NOT EXISTS license_accounts (
          license_id TEXT PRIMARY KEY,
          uid TEXT NOT NULL,
          email TEXT NOT NULL DEFAULT '',
          linked_at INTEGER NOT NULL,
          linked_by TEXT NOT NULL DEFAULT 'owner'
        );
        CREATE INDEX IF NOT EXISTS license_accounts_uid ON license_accounts (uid);"
    );
}

function drivebay_license_valid_uid($uid) {
    return is_string($uid) && $uid !== '' && strlen($uid) <= 128 && preg_match('/^[A-Za-z0-9:_.\-]+$/', $uid) === 1;
}

/** Higher is better. Unlimited-device licenses first, then edition, then the latest end date. */
function drivebay_license_rank($row) {
    $edition = strtolower((string) $row['edition']);
    $rank = ['enterprise' => 3, 'elite' => 2, 'pro' => 1];
    $score = isset($rank[$edition]) ? $rank[$edition] : 0;
    $unlimited = drivebay_license_devices_unlimited($row) ? 1 : 0;
    $end = ($row['expires'] === null || $row['expires'] === '') ? PHP_INT_MAX : (int) $row['expires'];
    return [$unlimited, $score, $end];
}

/** Licenses linked to this uid that are not revoked or expired, best first. */
function drivebay_license_linked_rows($ctx, $uid, $includeInactive = false) {
    if (!drivebay_license_valid_uid($uid)) {
        return [];
    }
    $pdo = $ctx['pdo'];
    drivebay_license_accounts_schema($pdo);
    $stmt = $pdo->prepare('SELECT l.* FROM licenses l JOIN license_accounts a ON a.license_id = l.id WHERE a.uid = ?');
    $stmt->execute([$uid]);
    $rows = [];
    foreach ($stmt->fetchAll() as $row) {
        if (!$includeInactive) {
            if ($row['revoked_at'] !== null) {
                continue;
            }
            if (drivebay_license_state(drivebay_license_row_to_license($row), $ctx['now']) === 'expired') {
                continue;
            }
        }
        $rows[] = $row;
    }
    usort($rows, function ($a, $b) {
        return drivebay_license_rank($b) <=> drivebay_license_rank($a);
    });
    return $rows;
}

function drivebay_license_linked_summaries($ctx, $uid) {
    $out = [];
    foreach (drivebay_license_linked_rows($ctx, $uid, true) as $row) {
        $summary = drivebay_license_summary($ctx, $row);
        $summary['state'] = $summary['revoked'] ? 'revoked' : drivebay_license_state($summary, $ctx['now']);
        $out[] = $summary;
    }
    return $out;
}

/**
 * Link the license behind a typed code or key to this account, then activate this device on it.
 * A license can belong to one account. Linking again from the same account is a no-op.
 */
function drivebay_license_link($ctx, $uid, $email, $keyText, $machine, $ip = '') {
    if (!drivebay_license_valid_uid($uid)) {
        throw new DrivebayLicenseError('bad_request', 400, 'Sign in again, then retry.');
    }
    $machineId = isset($machine['id']) ? (string) $machine['id'] : '';
    if (!preg_match('/^[A-Za-z0-9_.:-]{8,64}$/', $machineId)) {
        throw new DrivebayLicenseError('bad_request', 400, 'Machine id is missing or invalid.');
    }
    $row = drivebay_license_resolve($ctx, $keyText, $machineId, $ip);
    if ($row['revoked_at'] !== null) {
        throw new DrivebayLicenseError('revoked', 403, 'This license was revoked.' . ($row['revoked_reason'] !== '' ? ' ' . $row['revoked_reason'] : ''));
    }
    $license = drivebay_license_row_to_license($row);
    if (!empty($license['offline'])) {
        throw new DrivebayLicenseError('offline_license', 400, 'Offline Enterprise files are not linked to accounts. Use the file on each machine.');
    }
    if (drivebay_license_state($license, $ctx['now']) === 'expired') {
        throw new DrivebayLicenseError('expired', 410, 'This license has expired.', ['license' => $license]);
    }
    $pdo = $ctx['pdo'];
    drivebay_license_accounts_schema($pdo);
    $stmt = $pdo->prepare('SELECT uid FROM license_accounts WHERE license_id = ?');
    $stmt->execute([$row['id']]);
    $owner = $stmt->fetchColumn();
    if ($owner !== false && $owner !== $uid) {
        throw new DrivebayLicenseError('linked_elsewhere', 409, 'This license is already linked to a different account. Sign in with that account, or ask its owner to unlink it first.');
    }
    if ($owner === false) {
        $pdo->prepare('INSERT INTO license_accounts (license_id, uid, email, linked_at, linked_by) VALUES (?,?,?,?,?)')
            ->execute([$row['id'], $uid, substr((string) $email, 0, 200), $ctx['now'], 'owner']);
    }
    $result = drivebay_license_activate($ctx, $keyText, $machine, $ip);
    $result['linked'] = true;
    $result['alreadyLinked'] = $owner !== false;
    return $result;
}

/** Give the account back its license: activate this device on the best linked license that has a free seat. */
function drivebay_license_activate_for_account($ctx, $uid, $machine, $ip = '') {
    $rows = drivebay_license_linked_rows($ctx, $uid);
    if (!$rows) {
        return ['ok' => true, 'linked' => false, 'licenses' => []];
    }
    $firstError = null;
    foreach ($rows as $row) {
        try {
            $result = drivebay_license_activate($ctx, $row['license_key'], $machine, $ip);
            $result['linked'] = true;
            $result['licenses'] = drivebay_license_linked_summaries($ctx, $uid);
            return $result;
        } catch (DrivebayLicenseError $err) {
            if (!in_array($err->code_name, ['seats_full', 'expired', 'revoked'], true)) {
                throw $err;
            }
            if ($firstError === null) {
                $firstError = $err;
            }
        }
    }
    throw $firstError;
}

/** The account owner releases a license from the account (for a transfer). The license itself and its devices stay. */
function drivebay_license_unlink($ctx, $uid, $licenseId) {
    if (!drivebay_license_valid_uid($uid)) {
        throw new DrivebayLicenseError('bad_request', 400, 'Sign in again, then retry.');
    }
    $pdo = $ctx['pdo'];
    drivebay_license_accounts_schema($pdo);
    $stmt = $pdo->prepare('DELETE FROM license_accounts WHERE license_id = ? AND uid = ?');
    $stmt->execute([(string) $licenseId, $uid]);
    return $stmt->rowCount() > 0;
}

/** Admin only: link a license id to a uid without a code (support, owner licenses). Never called from public endpoints. */
function drivebay_license_admin_link($ctx, $licenseId, $uid, $email = '') {
    if (!drivebay_license_valid_uid($uid)) {
        throw new DrivebayLicenseError('bad_request', 400, 'Bad uid.');
    }
    $pdo = $ctx['pdo'];
    drivebay_license_accounts_schema($pdo);
    $stmt = $pdo->prepare('SELECT id FROM licenses WHERE id = ?');
    $stmt->execute([(string) $licenseId]);
    if (!$stmt->fetchColumn()) {
        throw new DrivebayLicenseError('unknown_license', 404, 'No such license id.');
    }
    $stmt = $pdo->prepare('SELECT uid FROM license_accounts WHERE license_id = ?');
    $stmt->execute([(string) $licenseId]);
    $owner = $stmt->fetchColumn();
    if ($owner !== false && $owner !== $uid) {
        throw new DrivebayLicenseError('linked_elsewhere', 409, 'Already linked to a different account. Unlink first.');
    }
    if ($owner === false) {
        $pdo->prepare('INSERT INTO license_accounts (license_id, uid, email, linked_at, linked_by) VALUES (?,?,?,?,?)')
            ->execute([(string) $licenseId, $uid, substr((string) $email, 0, 200), $ctx['now'], 'admin']);
    }
    return true;
}

function drivebay_license_admin_unlink($ctx, $licenseId) {
    $pdo = $ctx['pdo'];
    drivebay_license_accounts_schema($pdo);
    $stmt = $pdo->prepare('DELETE FROM license_accounts WHERE license_id = ?');
    $stmt->execute([(string) $licenseId]);
    return $stmt->rowCount() > 0;
}

/**
 * Device cap for an owner uid from the real license store. 0 means unlimited (also when nothing is linked,
 * so accounts that never linked a license behave exactly as before). Returns null when licensing is not set
 * up on this server or the lookup fails, so callers can fall back.
 */
function drivebay_license_device_limit_for_uid($uid, $ctx = null) {
    try {
        if ($ctx === null) {
            $dir = drivebay_license_dir();
            if (!is_file($dir . '/license.sqlite')) {
                return null;
            }
            $ctx = drivebay_license_ctx($dir, null, false);
        }
        $rows = drivebay_license_linked_rows($ctx, $uid);
        if (!$rows) {
            return null;
        }
        $limit = null;
        foreach ($rows as $row) {
            if (drivebay_license_devices_unlimited($row)) {
                return 0;
            }
            // Cap is the pool of the best active license; a plan counts devices of any kind.
            if ($limit === null) {
                $seats = (int) $row['seats'];
                $limit = $seats > 0 ? $seats : null;
            }
        }
        return $limit;
    } catch (Throwable $err) {
        return null;
    }
}
