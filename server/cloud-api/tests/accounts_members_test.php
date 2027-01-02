<?php
// The cloud device cap reads the license an owner linked to their account. Runs without config.php.
if (!function_exists('sodium_crypto_sign_detached')) {
    $compat = getenv('SODIUM_COMPAT_AUTOLOAD');
    if (!$compat || !is_file($compat)) {
        fwrite(STDERR, "ext-sodium is missing. Set SODIUM_COMPAT_AUTOLOAD to sodium_compat/autoload.php.\n");
        exit(2);
    }
    require $compat;
}
require dirname(__DIR__) . '/lib/members.php';
require dirname(__DIR__) . '/lib/license_init.php';
require dirname(__DIR__) . '/lib/license_accounts.php';

$failed = 0;
function expect($cond, $msg) {
    global $failed;
    if (!$cond) { fwrite(STDERR, "FAIL: $msg\n"); $failed++; } else { fwrite(STDOUT, "ok: $msg\n"); }
}

$dir = sys_get_temp_dir() . '/dbay-acct-' . bin2hex(random_bytes(4));
mkdir($dir, 0700, true);
drivebay_license_init($dir, hash('sha256', 'x'));
putenv('DRIVEBAY_LICENSE_DIR=' . $dir);
$ctx = drivebay_license_ctx($dir);
$pdo = new PDO('sqlite::memory:', null, null, array(PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION, PDO::ATTR_DEFAULT_FETCH_MODE => PDO::FETCH_ASSOC));
drivebay_init_members_schema($pdo);

expect(drivebay_network_device_limit($pdo, 'uid-free') === 0, 'an account with nothing linked is unlimited, as before');
list($key, $pro) = drivebay_license_create($ctx, array('edition' => 'pro', 'seats' => 3, 'termMonths' => 12));
drivebay_license_admin_link($ctx, $pro['id'], 'uid-pro');
expect(drivebay_network_device_limit($pdo, 'uid-pro') === 3, 'a linked Pro license caps the network at 3 devices');
list($ek, $elite) = drivebay_license_create($ctx, array('edition' => 'elite', 'seats' => 15, 'termMonths' => 12));
drivebay_license_admin_link($ctx, $elite['id'], 'uid-pro');
expect(drivebay_network_device_limit($pdo, 'uid-pro') === 15, 'linking Elite as well raises the cap to 15');
drivebay_license_revoke($ctx, $elite['id'], 'refund');
expect(drivebay_network_device_limit($pdo, 'uid-pro') === 3, 'a refunded license stops counting');
list($ok, $owner) = drivebay_license_create($ctx, array('edition' => 'elite', 'seats' => 65535, 'termMonths' => 0, 'updatesMonths' => -1));
drivebay_license_admin_link($ctx, $owner['id'], 'uid-owner');
expect(drivebay_network_device_limit($pdo, 'uid-owner') === 0, 'an owner license is unlimited');

# The older drivebay_licenses table still applies when nothing is linked.
$pdo->exec("CREATE TABLE drivebay_licenses (uid TEXT, seats INTEGER, edition TEXT, kind TEXT, devices_unlimited INTEGER, revoked INTEGER, updated_at TEXT)");
$pdo->prepare('INSERT INTO drivebay_licenses (uid, seats, edition, kind, devices_unlimited, revoked, updated_at) VALUES (?,?,?,?,?,?,?)')
    ->execute(array('uid-old', 3, 'pro', 'subscription', 0, 0, '2026-11-18'));
expect(drivebay_network_device_limit($pdo, 'uid-old') === 3, 'the older license table still works for accounts with no link');

putenv('DRIVEBAY_LICENSE_DIR=/nonexistent/path');
expect(drivebay_network_device_limit($pdo, 'uid-pro') === 0, 'without a license store the cap is unlimited and nothing breaks');
if ($failed) { fwrite(STDERR, "$failed test(s) failed\n"); exit(1); }
fwrite(STDOUT, "All account cap tests passed.\n");
