<?php
/**
 * Drivebay 3.38.15 invited-users (members) schema migration.
 * Run from the command line after uploading:
 *   php migrate-33815.php
 * It is safe to run more than once. Schema is also created automatically
 * on the next API request. Do not print configuration, tokens, or row contents.
 */

if (PHP_SAPI !== 'cli') {
    http_response_code(404);
    header('Content-Type: text/plain; charset=utf-8');
    echo "Not found.\n";
    exit;
}

require __DIR__ . '/lib/bootstrap.php';
require __DIR__ . '/lib/members.php';

$pdo = drivebay_pdo();
drivebay_init_members_schema($pdo);
fwrite(STDOUT, "Migration 33815 complete. Invited-user tables are ready.\n");
