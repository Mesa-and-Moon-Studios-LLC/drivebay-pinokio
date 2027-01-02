-- Drivebay 3.38.15 invited users (members).
-- Applied automatically by drivebay_init_members_schema() and migrate-33815.php.

CREATE TABLE IF NOT EXISTS drivebay_members (
  owner_uid VARCHAR(128) NOT NULL,
  member_key VARCHAR(64) NOT NULL,
  email VARCHAR(254) NOT NULL,
  member_uid VARCHAR(128) NOT NULL DEFAULT '',
  provider VARCHAR(128) NOT NULL DEFAULT '',
  role VARCHAR(16) NOT NULL DEFAULT 'user',
  status VARCHAR(16) NOT NULL DEFAULT 'invited',
  keep_folder INT NOT NULL DEFAULT 1,
  created_at DATETIME NOT NULL,
  accepted_at DATETIME,
  revoked_at DATETIME,
  PRIMARY KEY (owner_uid, member_key)
);

CREATE TABLE IF NOT EXISTS drivebay_member_devices (
  owner_uid VARCHAR(128) NOT NULL,
  member_key VARCHAR(64) NOT NULL,
  machine_id VARCHAR(64) NOT NULL,
  display_name VARCHAR(128) NOT NULL DEFAULT '',
  machine_type VARCHAR(16) NOT NULL DEFAULT 'pc',
  public_key TEXT NOT NULL,
  role VARCHAR(16) NOT NULL DEFAULT 'user',
  status VARCHAR(16) NOT NULL DEFAULT 'pending',
  last_seen DATETIME NOT NULL,
  PRIMARY KEY (owner_uid, machine_id)
);

CREATE TABLE IF NOT EXISTS drivebay_member_grants (
  owner_uid VARCHAR(128) NOT NULL,
  member_key VARCHAR(64) NOT NULL,
  machine_id VARCHAR(64) NOT NULL DEFAULT '*',
  path TEXT NOT NULL,
  kind VARCHAR(16) NOT NULL DEFAULT 'custom',
  access VARCHAR(8) NOT NULL DEFAULT 'ro',
  remote_access INT NOT NULL DEFAULT 0,
  PRIMARY KEY (owner_uid, member_key, machine_id, path(191))
);

CREATE TABLE IF NOT EXISTS drivebay_user_join_wraps (
  owner_uid VARCHAR(128) NOT NULL,
  wrap_id VARCHAR(64) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  alg VARCHAR(64) NOT NULL,
  wrapped_key TEXT NOT NULL,
  nonce VARCHAR(64) NOT NULL,
  salt VARCHAR(128) NOT NULL DEFAULT '',
  params TEXT NOT NULL,
  created_at DATETIME NOT NULL,
  PRIMARY KEY (owner_uid, wrap_id)
);

CREATE TABLE IF NOT EXISTS drivebay_member_directory (
  owner_uid VARCHAR(128) NOT NULL,
  machine_id VARCHAR(64) NOT NULL,
  ciphertext TEXT NOT NULL,
  nonce VARCHAR(64) NOT NULL,
  envelope_version INT NOT NULL DEFAULT 2,
  last_seen DATETIME NOT NULL,
  PRIMARY KEY (owner_uid, machine_id)
);
