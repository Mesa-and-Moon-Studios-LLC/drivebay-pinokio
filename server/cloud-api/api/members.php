<?php
require dirname(__DIR__) . '/lib/bootstrap.php';
require dirname(__DIR__) . '/lib/members.php';

try {
    $pdo = drivebay_pdo();
} catch (Exception $err) {
    drivebay_log('Cloud API database is not available.');
    drivebay_fail(500, 'Cloud API database is not available.');
}

$user = drivebay_bearer();
$method = isset($_SERVER['REQUEST_METHOD']) ? $_SERVER['REQUEST_METHOD'] : 'GET';
$body = $method === 'GET' ? array() : drivebay_body();
$result = drivebay_members_handle($pdo, $user, $method, $body, $_GET);
drivebay_json($result['body'], $result['status']);
