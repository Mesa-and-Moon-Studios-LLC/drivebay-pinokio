<?php
/**
 * Cloud API invited-users tests. Uses an isolated SQLite file. No config.php or network.
 */

require dirname(__DIR__) . '/server/cloud-api/lib/members.php';

$failed = 0;
function expect($cond, $msg) {
    global $failed;
    if (!$cond) {
        fwrite(STDERR, "FAIL: $msg\n");
        $failed++;
    } else {
        fwrite(STDOUT, "ok: $msg\n");
    }
}

$dir = sys_get_temp_dir() . '/db-members-' . bin2hex(random_bytes(4));
mkdir($dir, 0700);
$pdo = new PDO('sqlite:' . $dir . '/test.sqlite');
$pdo->setAttribute(PDO::ATTR_ERRMODE, PDO::ERRMODE_EXCEPTION);
$pdo->setAttribute(PDO::ATTR_DEFAULT_FETCH_MODE, PDO::FETCH_ASSOC);
$pdo->exec("CREATE TABLE drivebay_machines (
  uid TEXT NOT NULL, machine_id TEXT NOT NULL, display_name TEXT NOT NULL DEFAULT '',
  machine_type TEXT NOT NULL DEFAULT 'pc', tailscale_host TEXT NOT NULL DEFAULT '',
  lan_address TEXT NOT NULL DEFAULT '', port INTEGER NOT NULL DEFAULT 0,
  public_key TEXT NOT NULL DEFAULT '', last_seen TEXT NOT NULL,
  hidden INTEGER NOT NULL DEFAULT 0, direct_internet INTEGER NOT NULL DEFAULT 0,
  public_host TEXT NOT NULL DEFAULT '', envelope_version INTEGER NOT NULL DEFAULT 1,
  ciphertext TEXT NOT NULL DEFAULT '', nonce TEXT NOT NULL DEFAULT '',
  PRIMARY KEY (uid, machine_id)
)");
drivebay_init_members_schema($pdo);

$owner = array('sub' => 'uid-aaron', 'email' => 'aaron@mesaandmoon.com', 'firebase' => array('sign_in_provider' => 'google.com'));
$alex = array('sub' => 'uid-alex', 'email' => 'alex@gmail.com', 'firebase' => array('sign_in_provider' => 'google.com'));
$appleAlex = array('sub' => 'uid-alex-apple', 'email' => 'alex@gmail.com', 'firebase' => array('sign_in_provider' => 'apple.com'));
$stranger = array('sub' => 'uid-eve', 'email' => 'eve@example.com', 'firebase' => array('sign_in_provider' => 'google.com'));

$invited = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'invite', 'email' => 'Alex@Gmail.com', 'provider' => 'google.com'));
expect(!empty($invited['body']['ok']), 'owner can invite a Google account');
expect($invited['body']['member']['email'] === 'alex@gmail.com', 'email is normalized');
expect($invited['body']['member']['role'] === 'user', 'invited role is user');
$grants = $invited['body']['member']['grants'];
$kinds = array();
foreach ($grants as $g) { $kinds[$g['kind']] = $g['access']; }
expect(($kinds['shared'] ?? '') === 'ro', 'default Shared is read-only');
expect(($kinds['private'] ?? '') === 'rw', 'default private folder is read-write');
$memberKey = $invited['body']['member']['memberKey'];

$wrongPerson = drivebay_members_handle($pdo, $stranger, 'POST', array('action' => 'accept', 'ownerUid' => 'uid-aaron'));
expect(empty($wrongPerson['body']['ok']), 'uninvited account cannot accept');

$wrongProvider = drivebay_members_handle($pdo, $appleAlex, 'POST', array('action' => 'accept', 'ownerUid' => 'uid-aaron'));
expect(empty($wrongProvider['body']['ok']), 'Apple sign-in is refused when the invite is Google-only');

$accepted = drivebay_members_handle($pdo, $alex, 'POST', array('action' => 'accept', 'ownerUid' => 'uid-aaron'));
expect(!empty($accepted['body']['ok']), 'invited Google account can accept');

$device = array(
    'action' => 'register-device',
    'ownerUid' => 'uid-aaron',
    'memberKey' => $memberKey,
    'machineId' => 'user-phone-0002',
    'displayName' => 'Alex phone',
    'type' => 'phone',
    'publicKey' => str_repeat('A', 32),
);
$registered = drivebay_members_handle($pdo, $alex, 'POST', $device);
expect(!empty($registered['body']['ok']), 'active member can register a device');
expect(($registered['body']['role'] ?? '') === 'user', 'registered device role is user');

$alexInvite = drivebay_members_handle($pdo, $alex, 'POST', array('action' => 'invite', 'email' => 'friend@gmail.com'));
// A member inviting would create invites on THEIR uid as owner, not on Aaron's network.
$onAaron = drivebay_find_member_by_email($pdo, 'uid-aaron', 'friend@gmail.com');
expect($onAaron === null, 'a user cannot invite people onto the owner network');

$alexGrants = drivebay_members_handle($pdo, $alex, 'POST', array('action' => 'set-grants', 'memberKey' => $memberKey, 'grants' => array()));
expect($alexGrants['status'] === 404, 'a user cannot change grants on the owner network');

$alexRemove = drivebay_members_handle($pdo, $alex, 'POST', array('action' => 'remove', 'memberKey' => $memberKey));
expect($alexRemove['status'] === 404, 'a user cannot remove members on the owner network');

$lookup = drivebay_lookup_membership($pdo, 'uid-aaron', array('email' => 'alex@gmail.com', 'machineId' => 'user-phone-0002'));
expect(!empty($lookup['ok']) && $lookup['role'] === 'user', 'host can look up an invited user');
expect($lookup['device']['role'] === 'user', 'looked-up device is a user');

$removed = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'remove', 'memberKey' => $memberKey, 'keepFolder' => false));
expect(!empty($removed['body']['ok']) && $removed['body']['keepFolder'] === false, 'owner can remove a user and delete their folder');
$gone = drivebay_lookup_membership($pdo, 'uid-aaron', array('email' => 'alex@gmail.com'));
expect(empty($gone['ok']), 'revoked user is no longer a member');

# Device cap: simulate a Pro plan with 3 seats using a licenses table.
$pdo->exec("CREATE TABLE drivebay_licenses (uid TEXT, seats INTEGER, edition TEXT, kind TEXT, devices_unlimited INTEGER, revoked INTEGER, updated_at TEXT)");
$pdo->prepare('INSERT INTO drivebay_licenses (uid, seats, edition, kind, devices_unlimited, revoked, updated_at) VALUES (?,?,?,?,?,?,?)')
    ->execute(array('uid-aaron', 3, 'pro', 'subscription', 0, 0, '2026-11-18'));
expect(drivebay_network_device_limit($pdo, 'uid-aaron') === 3, 'Pro plan is 3 devices');
$pdo->prepare('INSERT INTO drivebay_machines (uid, machine_id, display_name, last_seen, public_key) VALUES (?,?,?,?,?)')
    ->execute(array('uid-aaron', 'owner-pc-00000001', 'PC', '2026-11-18', str_repeat('B', 32)));
$pdo->prepare('INSERT INTO drivebay_machines (uid, machine_id, display_name, last_seen, public_key) VALUES (?,?,?,?,?)')
    ->execute(array('uid-aaron', 'owner-mac-00000002', 'Mac', '2026-11-18', str_repeat('B', 32)));
# re-invite and accept so we can register
drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'invite', 'email' => 'alex@gmail.com', 'provider' => 'google.com'));
drivebay_members_handle($pdo, $alex, 'POST', array('action' => 'accept', 'ownerUid' => 'uid-aaron'));
$fresh = drivebay_find_member_by_email($pdo, 'uid-aaron', 'alex@gmail.com');
$capOk = drivebay_members_handle($pdo, $alex, 'POST', array(
    'action' => 'register-device', 'ownerUid' => 'uid-aaron', 'memberKey' => $fresh['member_key'],
    'machineId' => 'user-phone-cap01', 'displayName' => 'Phone', 'type' => 'phone', 'publicKey' => str_repeat('C', 32),
));
expect(!empty($capOk['body']['ok']), 'third device (a user phone) is allowed on Pro');
$capFail = drivebay_members_handle($pdo, $alex, 'POST', array(
    'action' => 'register-device', 'ownerUid' => 'uid-aaron', 'memberKey' => $fresh['member_key'],
    'machineId' => 'user-phone-cap02', 'displayName' => 'Phone 2', 'type' => 'phone', 'publicKey' => str_repeat('D', 32),
));
expect(empty($capFail['body']['ok']) && $capFail['status'] === 403, 'fourth device is refused when the user would exceed the cap');

# unlimited owner/lifetime
$pdo->prepare('UPDATE drivebay_licenses SET kind = ?, seats = ?, devices_unlimited = ? WHERE uid = ?')
    ->execute(array('owner', 65535, 1, 'uid-aaron'));
expect(drivebay_network_device_limit($pdo, 'uid-aaron') === 0, 'owner codes are unlimited');

// 3.39.1: the Android app once sent a blank device key; the server must say so clearly.
$selfInvite = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'invite', 'email' => 'Aaron@MesaAndMoon.com'));
expect($selfInvite['status'] === 400 && empty($selfInvite['body']['ok']), 'an owner cannot invite their own account');
expect(strpos($selfInvite['body']['error'] ?? '', 'your own account') !== false, 'the self-invite error is plain');
expect(drivebay_find_member_by_email($pdo, 'uid-aaron', 'aaron@mesaandmoon.com') === null, 'no self-invite row is written');

$bob = array('sub' => 'uid-bob', 'email' => 'bob@gmail.com', 'firebase' => array('sign_in_provider' => 'google.com'));
$bobInvite = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'invite', 'email' => 'bob@gmail.com', 'provider' => 'google.com'));
$bobKey = $bobInvite['body']['member']['memberKey'];
$blank = drivebay_members_handle($pdo, $bob, 'POST', array(
    'action' => 'register-device', 'ownerUid' => 'uid-aaron', 'memberKey' => $bobKey,
    'machineId' => 'phone-blankkey0001', 'displayName' => 'Phone', 'type' => 'phone', 'publicKey' => '',
));
expect(empty($blank['body']['ok']), 'a device with no key is refused');
expect(strpos($blank['body']['error'] ?? '', 'did not send a device key') !== false, 'the blank-key error says what happened');
$withKey = drivebay_members_handle($pdo, $bob, 'POST', array(
    'action' => 'register-device', 'ownerUid' => 'uid-aaron', 'memberKey' => $bobKey,
    'machineId' => 'phone-blankkey0001', 'displayName' => 'Phone', 'type' => 'phone', 'publicKey' => str_repeat('E', 44),
));
expect(!empty($withKey['body']['ok']), 'the same device registers once it sends its key');

// 3.39.2: owner assigns a member to more of their machines.
$ins = $pdo->prepare("INSERT INTO drivebay_machines (uid, machine_id, display_name, machine_type, last_seen) VALUES (?, ?, ?, ?, ?)");
foreach (array(array('uid-aaron', 'pc-aaron-0001', "Aaron's PC", 'pc'), array('uid-aaron', 'mac-aaron-0001', "Aaron's Mac Mini", 'mac'), array('uid-eve', 'eve-machine-001', "Eve's", 'pc')) as $m) {
    $ins->execute(array($m[0], $m[1], $m[2], $m[3], gmdate('Y-m-d H:i:s')));
}
$bobNoted = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'note-machine-approved', 'memberKey' => $bobKey, 'machineId' => 'pc-aaron-0001'));
expect(!empty($bobNoted['body']['ok']) && $bobNoted['body']['machines'][0]['source'] === 'approved', 'the approving machine is recorded as approved');
$assigned = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-member-machines', 'memberKey' => $bobKey, 'machineIds' => array('mac-aaron-0001', 'pc-aaron-0001')));
expect(!empty($assigned['body']['ok']), 'the owner can assign a member to another machine');
$bySource = array();
foreach ($assigned['body']['machines'] as $m) { $bySource[$m['machineId']] = $m['source']; }
expect(($bySource['mac-aaron-0001'] ?? '') === 'assigned', 'the Mac is assigned');
expect(($bySource['pc-aaron-0001'] ?? '') === 'approved', 'the approving machine stays approved, not turned into an assignment');
$foreignMachine = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-member-machines', 'memberKey' => $bobKey, 'machineIds' => array('eve-machine-001')));
expect(empty($foreignMachine['body']['ok']), 'a machine from another login cannot be assigned');
$junk = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-member-machines', 'memberKey' => $bobKey, 'machineIds' => array('x')));
expect(empty($junk['body']['ok']), 'a malformed machine id is refused');
$byMember = drivebay_members_handle($pdo, $bob, 'POST', array('action' => 'set-member-machines', 'memberKey' => $bobKey, 'machineIds' => array('mac-aaron-0001')));
expect(empty($byMember['body']['ok']) && $byMember['status'] === 400, 'an invited user cannot assign machines');
$byMember2 = drivebay_members_handle($pdo, $bob, 'POST', array('action' => 'note-machine-approved', 'memberKey' => $bobKey, 'machineId' => 'mac-aaron-0001'));
expect(empty($byMember2['body']['ok']), 'an invited user cannot mark a machine as approved');
$looked = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'membership', 'memberKey' => $bobKey, 'machineId' => 'phone-blankkey0001'));
$seen = array();
foreach ($looked['body']['machines'] as $m) { $seen[$m['machineId']] = $m['source']; }
expect(($seen['mac-aaron-0001'] ?? '') === 'assigned', 'a host lookup returns the assigned machines');
$listed = drivebay_members_handle($pdo, $owner, 'GET', array());
$row = null; foreach ($listed['body']['members'] as $mm) { if ($mm['memberKey'] === $bobKey) $row = $mm; }
expect($row && count($row['machines']) === 2, 'the owner list shows each member\'s machines');
$asBob = drivebay_members_handle($pdo, $bob, 'GET', array());
$mine = $asBob['body']['memberships'][0]['member']['machines'] ?? array();
expect(count($mine) === 2, 'the member sees which machines they were assigned');
$cleared = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-member-machines', 'memberKey' => $bobKey, 'machineIds' => array()));
expect(count($cleared['body']['machines']) === 1 && $cleared['body']['machines'][0]['source'] === 'approved', 'unassigning removes the assignment and keeps the approving machine');
$forgot = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'note-machine-forgotten', 'memberKey' => $bobKey, 'machineId' => 'pc-aaron-0001'));
expect(count($forgot['body']['machines']) === 0, 'forgetting the device on the approving machine drops its approved row');
drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-member-machines', 'memberKey' => $bobKey, 'machineIds' => array('mac-aaron-0001')));
// 3.39.2: only host computers can be assigned, never phones or a person's own devices.
$ins->execute(array('uid-aaron', 'phone-aaron-0001', "Aaron's S25", 'phone', gmdate('Y-m-d H:i:s')));
$ins->execute(array('uid-aaron', 'phone-blankkey0001', 'Their phone as a machine row', 'pc', gmdate('Y-m-d H:i:s')));
$toPhone = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-member-machines', 'memberKey' => $bobKey, 'machineIds' => array('phone-aaron-0001')));
expect(empty($toPhone['body']['ok']) && $toPhone['status'] === 400, 'a phone cannot be assigned');
$toOwnDevice = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-member-machines', 'memberKey' => $bobKey, 'machineIds' => array('phone-blankkey0001')));
expect(empty($toOwnDevice['body']['ok']) && $toOwnDevice['status'] === 400, "a person's own device cannot be assigned");
// Per-machine Shared / private switches: access 'none' on one machine, nothing deleted.
$g = array(
    array('machineId' => '*', 'path' => 'shared', 'kind' => 'shared', 'access' => 'ro'),
    array('machineId' => '*', 'path' => 'private', 'kind' => 'private', 'access' => 'rw'),
    array('machineId' => 'mac-aaron-0001', 'path' => 'private', 'kind' => 'private', 'access' => 'none'),
);
$setOff = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-grants', 'memberKey' => $bobKey, 'grants' => $g));
$offRow = null;
foreach ($setOff['body']['grants'] ?? array() as $row) { if ($row['machineId'] === 'mac-aaron-0001') { $offRow = $row; } }
expect(!empty($setOff['body']['ok']) && $offRow && $offRow['access'] === 'none' && $offRow['kind'] === 'private', 'private can be switched off for one machine');
$bad1 = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-grants', 'memberKey' => $bobKey, 'grants' => array(array('machineId' => '*', 'path' => 'shared', 'kind' => 'shared', 'access' => 'none'))));
expect(empty($bad1['body']['ok']), 'Shared cannot be switched off for all machines with a none row');
$bad2 = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-grants', 'memberKey' => $bobKey, 'grants' => array(array('machineId' => 'mac-aaron-0001', 'path' => '/etc', 'kind' => 'custom', 'access' => 'none'))));
expect(empty($bad2['body']['ok']), 'a custom folder cannot use none');
$byUser = drivebay_members_handle($pdo, $bob, 'POST', array('action' => 'set-grants', 'memberKey' => $bobKey, 'grants' => $g));
expect(empty($byUser['body']['ok']), 'an invited user cannot change grants');
// 3.39.2: the main device. A computer only, owner-only, default from the first approval, shown to hosts and people.
$ins->execute(array('uid-aaron', 'linux-aaron-0001', "Aaron's Linux box", 'linux', gmdate('Y-m-d H:i:s')));
$listed = drivebay_members_handle($pdo, $owner, 'GET', array());
expect(($listed['body']['mainDevice']['machineId'] ?? '') !== '' && empty($listed['body']['mainDevice']['explicit']), 'a default main device is offered before one is chosen');
expect(strpos($listed['body']['mainDevice']['machineId'], 'phone') === false, 'the default main device is never a phone');
$mainPhone = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-main-device', 'machineId' => 'phone-aaron-0001'));
expect(empty($mainPhone['body']['ok']) && $mainPhone['status'] === 400, 'a phone cannot be the main device');
$mainMember = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-main-device', 'machineId' => 'phone-blankkey0001'));
expect(empty($mainMember['body']['ok']), "a person's device cannot be the main device");
$mainForeign = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-main-device', 'machineId' => 'eve-machine-001'));
expect(empty($mainForeign['body']['ok']), "someone else's machine cannot be the main device");
$mainBob = drivebay_members_handle($pdo, $bob, 'POST', array('action' => 'set-main-device', 'machineId' => 'mac-aaron-0001'));
expect(empty($mainBob['body']['ok']), "an invited user cannot set the owner's main device");
$mainOk = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-main-device', 'machineId' => 'mac-aaron-0001'));
expect(!empty($mainOk['body']['ok']) && $mainOk['body']['mainDevice']['machineId'] === 'mac-aaron-0001' && $mainOk['body']['mainDevice']['explicit'] === true, 'the owner can choose a computer as the main device');
$lk = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'membership', 'memberKey' => $bobKey, 'machineId' => 'phone-blankkey0001'));
$mainRow = null;
foreach ($lk['body']['machines'] ?? array() as $m) { if ($m['machineId'] === 'mac-aaron-0001') { $mainRow = $m; } }
expect($mainRow && $mainRow['source'] === 'main' && ($lk['body']['mainMachineId'] ?? '') === 'mac-aaron-0001', 'a host sees the main device as trusted by default');
$assignMain = drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'set-member-machines', 'memberKey' => $bobKey, 'machineIds' => array('mac-aaron-0001', 'linux-aaron-0001')));
$rawAssigned = array();
foreach (drivebay_list_member_machines($pdo, 'uid-aaron', $bobKey) as $m) { $rawAssigned[$m['machineId']] = $m['source']; }
expect(!isset($rawAssigned['mac-aaron-0001']) && ($rawAssigned['linux-aaron-0001'] ?? '') === 'assigned', 'the main device is never stored as an assignment');
$people = drivebay_members_handle($pdo, $owner, 'GET', array());
expect(($people['body']['mainDevice']['machineId'] ?? '') === 'mac-aaron-0001', 'the owner list shows the chosen main device');
// The first invite from a computer makes it the main device when none was chosen.
$dana = array('sub' => 'uid-dana', 'email' => 'dana@mesaandmoon.com', 'firebase' => array('sign_in_provider' => 'google.com'));
$ins->execute(array('uid-dana', 'dana-laptop-0001', "Dana's laptop", 'windows', gmdate('Y-m-d H:i:s')));
$ins->execute(array('uid-dana', 'dana-phone-00001', "Dana's phone", 'android', gmdate('Y-m-d H:i:s')));
$danaInvite = drivebay_members_handle($pdo, $dana, 'POST', array('action' => 'invite', 'email' => 'friend2@gmail.com', 'machineId' => 'dana-phone-00001'));
expect(($danaInvite['body']['mainDevice']['machineId'] ?? '') === 'dana-laptop-0001' && empty($danaInvite['body']['mainDevice']['explicit']), 'a phone sending the first invite does not become the main device');
$danaInvite2 = drivebay_members_handle($pdo, $dana, 'POST', array('action' => 'invite', 'email' => 'friend3@gmail.com', 'machineId' => 'dana-laptop-0001'));
expect(($danaInvite2['body']['mainDevice']['machineId'] ?? '') === 'dana-laptop-0001' && $danaInvite2['body']['mainDevice']['explicit'] === true, 'the computer that sends the first invite becomes the main device');
drivebay_members_handle($pdo, $owner, 'POST', array('action' => 'remove', 'memberKey' => $bobKey));
$after = drivebay_list_member_machines($pdo, 'uid-aaron', $bobKey);
expect(count($after) === 0, 'removing a person clears their machine assignments');

if ($failed) {
    fwrite(STDERR, "$failed test(s) failed\n");
    exit(1);
}
fwrite(STDOUT, "All cloud member tests passed.\n");
