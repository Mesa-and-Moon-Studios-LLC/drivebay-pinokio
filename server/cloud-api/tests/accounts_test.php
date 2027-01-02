<?php
require __DIR__ . '/bootstrap.php';
require_once dirname(__DIR__) . '/lib/license_accounts.php';

const NOW = 1795000000;
$dir = t_tmpdir();
drivebay_license_init($dir, hash('sha256', 'x'));
$ctx = drivebay_license_ctx($dir, NOW);
$m = function ($n) { return ['id' => 'machine-acct-' . str_pad((string) $n, 4, '0', STR_PAD_LEFT), 'name' => 'Device ' . $n, 'platform' => 'windows', 'appVersion' => '3.39.0']; };

echo "link a purchase code to an account\n";
[$code] = drivebay_code_create($ctx, ['edition' => 'pro', 'seats' => 3, 'termMonths' => 12, 'kind' => 'purchase']);
$r = drivebay_license_link($ctx, 'uidAlice', 'alice@example.test', $code, $m(1), '1.1.1.1');
t_ok($r['linked'] === true && $r['alreadyLinked'] === false && $r['license']['edition'] === 'pro', 'redeem + link activates this device');
t_ok(strpos($r['licenseKey'], 'DBAY-') === 0 && strpos($r['receipt'], 'DBAR1.') === 0, 'link returns the long key and a receipt');
$again = drivebay_license_link($ctx, 'uidAlice', 'alice@example.test', $code, $m(1), '1.1.1.1');
t_ok($again['alreadyLinked'] === true, 'linking twice from the same account is harmless');
t_throws(function () use ($ctx, $code, $m) { drivebay_license_link($ctx, 'uidBob', 'bob@example.test', $code, $m(9), '2.2.2.2'); }, 'linked_elsewhere', 'a second account cannot take a linked license');
t_throws(function () use ($ctx, $r, $m) { drivebay_license_link($ctx, 'uidBob', '', $r['licenseKey'], $m(9), '2.2.2.2'); }, 'linked_elsewhere', 'the long key cannot be used to take it either');
$unknown = drivebay_code_generate();
t_throws(function () use ($ctx, $m, $unknown) { drivebay_license_link($ctx, 'uidBob', '', $unknown, $m(9), '2.2.2.2'); }, 'unknown_code', 'a well-formed code that was never issued is refused');
t_throws(function () use ($ctx, $code, $m) { drivebay_license_link($ctx, '', '', $code, $m(9), '2.2.2.2'); }, 'bad_request', 'missing uid is refused');
t_throws(function () use ($ctx, $code) { drivebay_license_link($ctx, 'uidAlice', '', $code, ['id' => 'short'], '1.1.1.1'); }, 'bad_request', 'bad machine id is refused');

echo "the account follows the person across devices\n";
$a2 = drivebay_license_activate_for_account($ctx, 'uidAlice', $m(2), '3.3.3.3');
t_ok($a2['linked'] === true && $a2['license']['edition'] === 'pro' && $a2['licenseKey'] === $r['licenseKey'], 'second device gets the same license without a code');
$a3 = drivebay_license_activate_for_account($ctx, 'uidAlice', $m(3), '3.3.3.3');
t_ok($a3['license']['seatsUsed'] === 3, 'three devices use the three seats');
t_throws(function () use ($ctx, $m) { drivebay_license_activate_for_account($ctx, 'uidAlice', $m(4), '3.3.3.3'); }, 'seats_full', 'a fourth device hits the seat cap');
$none = drivebay_license_activate_for_account($ctx, 'uidCarol', $m(5), '3.3.3.3');
t_ok($none['linked'] === false && $none['licenses'] === [], 'an account with nothing linked gets a clean empty answer and uses no seat');
t_ok(drivebay_license_seats_used($ctx, $r['license']['id']) === 3, 'the empty answer did not consume a seat');
$sums = drivebay_license_linked_summaries($ctx, 'uidAlice');
t_ok(count($sums) === 1 && $sums[0]['state'] === 'active' && $sums[0]['seatsUsed'] === 3, 'summary lists the linked license');

echo "best license wins\n";
[$eliteKey, $elite] = drivebay_license_create($ctx, ['edition' => 'elite', 'seats' => 15, 'termMonths' => 12]);
drivebay_license_admin_link($ctx, $elite['id'], 'uidAlice', 'alice@example.test');
$rows = drivebay_license_linked_rows($ctx, 'uidAlice');
t_ok(count($rows) === 2 && $rows[0]['edition'] === 'elite', 'elite ranks above pro');
$a4 = drivebay_license_activate_for_account($ctx, 'uidAlice', $m(4), '3.3.3.3');
t_ok($a4['license']['edition'] === 'elite', 'a new device activates on the best license');
t_ok(drivebay_license_device_limit_for_uid('uidAlice', $ctx) === 15, 'cloud device cap reads Elite 15 from the linked license');

echo "revocation and expiry\n";
drivebay_license_revoke($ctx, $elite['id'], 'refund');
t_ok(drivebay_license_linked_rows($ctx, 'uidAlice')[0]['edition'] === 'pro', 'a revoked license drops out of the active list');
t_ok(drivebay_license_device_limit_for_uid('uidAlice', $ctx) === 3, 'device cap falls back to the Pro license');
$revokedSum = array_values(array_filter(drivebay_license_linked_summaries($ctx, 'uidAlice'), function ($s) use ($elite) { return $s['id'] === $elite['id']; }));
t_ok($revokedSum[0]['state'] === 'revoked', 'the summary still shows it as revoked');
$ctxLater = drivebay_license_ctx($dir, NOW + 800 * 86400);
t_ok(drivebay_license_linked_rows($ctxLater, 'uidAlice') === [], 'an expired license is not offered');
t_ok(drivebay_license_device_limit_for_uid('uidAlice', $ctxLater) === null, 'with nothing active the cap lookup defers to the default');

echo "owner and lifetime stay unlimited; unlinked stays as before\n";
[$ownerKey, $owner] = drivebay_license_create($ctx, ['edition' => 'elite', 'seats' => 65535, 'termMonths' => 0, 'updatesMonths' => -1, 'label' => 'owner']);
drivebay_license_admin_link($ctx, $owner['id'], 'uidOwner');
t_ok(drivebay_license_device_limit_for_uid('uidOwner', $ctx) === 0, 'owner license is unlimited');
t_ok(drivebay_license_device_limit_for_uid('uidNobody', $ctx) === null, 'an account with no link has no entry, so existing behavior is untouched');

echo "unlinking\n";
t_ok(drivebay_license_unlink($ctx, 'uidBob', $r['license']['id']) === false, 'another account cannot unlink it');
t_ok(drivebay_license_unlink($ctx, 'uidAlice', $r['license']['id']) === true, 'the owner can unlink');
$blob = drivebay_license_link($ctx, 'uidBob', 'bob@example.test', $code, $m(1), '2.2.2.2');
t_ok($blob['linked'] === true && $blob['alreadyLinked'] === false, 'after an unlink another account can take it (transfer)');
t_ok(drivebay_license_admin_unlink($ctx, $owner['id']) === true && drivebay_license_device_limit_for_uid('uidOwner', $ctx) === null, 'admin can unlink');
t_throws(function () use ($ctx) { drivebay_license_admin_link($ctx, 'ffffffffffffffff', 'uidX'); }, 'unknown_license', 'admin link needs a real license id');

t_finish();
