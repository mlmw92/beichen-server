CREATE TABLE IF NOT EXISTS nodes (
    hostname VARCHAR(255) PRIMARY KEY,
    mode VARCHAR(64),
    display_name VARCHAR(255),
    ip VARCHAR(64),
    os VARCHAR(128),
    arch VARCHAR(64),
    group_name VARCHAR(128),
    labels TEXT,
    version VARCHAR(64),
    host_info TEXT,
    log_sources TEXT,
    status VARCHAR(32),
    last_seen BIGINT,
    created_at BIGINT,
    updated_at BIGINT
);

CREATE TABLE IF NOT EXISTS node_groups (
    name VARCHAR(128) PRIMARY KEY,
    description VARCHAR(255),
    created_at BIGINT
);

CREATE TABLE IF NOT EXISTS config_documents (
    namespace VARCHAR(64) PRIMARY KEY,
    version BIGINT NOT NULL DEFAULT 1,
    payload TEXT NOT NULL,
    updated_at BIGINT NOT NULL,
    updated_by VARCHAR(128) NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS audit_events (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    time_ms BIGINT NOT NULL,
    user_name VARCHAR(191) NOT NULL DEFAULT '',
    method VARCHAR(32) NOT NULL DEFAULT '',
    path VARCHAR(1024) NOT NULL DEFAULT '',
    status INT NOT NULL DEFAULT 0,
    remote_ip VARCHAR(64) NOT NULL DEFAULT '',
    source_loc VARCHAR(191) NOT NULL DEFAULT '',
    succeeded TINYINT NOT NULL DEFAULT 0,
    category VARCHAR(128) NOT NULL DEFAULT '',
    action VARCHAR(191) NOT NULL DEFAULT '',
    detail TEXT NOT NULL,
    request_id VARCHAR(64) NOT NULL DEFAULT '',
    seq BIGINT NOT NULL DEFAULT 0,
    prev_hash VARCHAR(64) NOT NULL DEFAULT '',
    hash VARCHAR(64) NOT NULL DEFAULT '',
    key_fp VARCHAR(64) NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS audit_chain (
    id INT PRIMARY KEY,
    seq BIGINT NOT NULL DEFAULT 0,
    hash VARCHAR(64) NOT NULL DEFAULT '',
    key_fingerprint VARCHAR(64) NOT NULL DEFAULT '',
    updated_ms BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS ops_tasks (
    id VARCHAR(64) PRIMARY KEY,
    batch_id VARCHAR(64) NOT NULL DEFAULT '',
    node VARCHAR(255) NOT NULL DEFAULT '',
    kind VARCHAR(64) NOT NULL DEFAULT '',
    state VARCHAR(32) NOT NULL DEFAULT '',
    created_at BIGINT NOT NULL DEFAULT 0,
    done_at BIGINT NOT NULL DEFAULT 0,
    task_json TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS ops_meta (
    `key` VARCHAR(64) PRIMARY KEY,
    `value` TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS ops_caps (
    node VARCHAR(255) PRIMARY KEY,
    kinds TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS asset_types (
    `key` VARCHAR(64) PRIMARY KEY,
    title VARCHAR(255) NOT NULL DEFAULT '',
    builtin TINYINT NOT NULL DEFAULT 0,
    `schema` TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS assets (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    type_key VARCHAR(64) NOT NULL,
    natural_key VARCHAR(255) NOT NULL,
    name VARCHAR(255) NOT NULL DEFAULT '',
    node VARCHAR(255) NOT NULL DEFAULT '',
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    UNIQUE(type_key, natural_key)
);

CREATE TABLE IF NOT EXISTS asset_attrs (
    asset_id BIGINT NOT NULL,
    `key` VARCHAR(128) NOT NULL,
    `value` TEXT NOT NULL,
    source VARCHAR(32) NOT NULL,
    updated_at BIGINT NOT NULL,
    updated_by VARCHAR(128) NOT NULL DEFAULT '',
    PRIMARY KEY(asset_id, `key`, source)
);

CREATE TABLE IF NOT EXISTS asset_ignored (
    asset_id BIGINT PRIMARY KEY,
    reason TEXT NOT NULL,
    ignored_by VARCHAR(128) NOT NULL DEFAULT '',
    ignored_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS asset_seen (
    asset_id BIGINT PRIMARY KEY,
    last_seen_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS asset_changes (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    asset_id BIGINT NOT NULL,
    field VARCHAR(128) NOT NULL,
    old_value TEXT NOT NULL,
    new_value TEXT NOT NULL,
    source VARCHAR(32) NOT NULL DEFAULT '',
    actor VARCHAR(128) NOT NULL DEFAULT '',
    kind VARCHAR(64) NOT NULL DEFAULT '',
    at BIGINT NOT NULL,
    request_id VARCHAR(64) NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS asset_links (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    from_id BIGINT NOT NULL,
    to_id BIGINT NOT NULL,
    kind VARCHAR(64) NOT NULL,
    source VARCHAR(32) NOT NULL DEFAULT 'discovery',
    created_at BIGINT NOT NULL,
    UNIQUE(from_id, to_id, kind)
);

CREATE TABLE IF NOT EXISTS asset_link_suppressions (
    from_id BIGINT NOT NULL,
    to_id BIGINT NOT NULL,
    kind VARCHAR(64) NOT NULL,
    created_at BIGINT NOT NULL,
    created_by VARCHAR(128) NOT NULL DEFAULT '',
    PRIMARY KEY(from_id, to_id, kind)
);

CREATE TABLE IF NOT EXISTS asset_labels (
    asset_id BIGINT NOT NULL,
    `key` VARCHAR(128) NOT NULL,
    `value` TEXT NOT NULL,
    updated_at BIGINT NOT NULL,
    updated_by VARCHAR(128) NOT NULL DEFAULT '',
    PRIMARY KEY(asset_id, `key`)
);

CREATE TABLE IF NOT EXISTS alert_acks (
    ack_key VARCHAR(512) PRIMARY KEY,
    rule VARCHAR(512) NOT NULL DEFAULT '',
    host VARCHAR(255) NOT NULL DEFAULT '',
    instance VARCHAR(1024) NOT NULL DEFAULT '',
    starts_at BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL DEFAULT 'pending',
    user_name VARCHAR(128) NOT NULL DEFAULT '',
    assignee VARCHAR(128) NOT NULL DEFAULT '',
    time_ms BIGINT NOT NULL DEFAULT 0,
    ack_time_ms BIGINT NOT NULL DEFAULT 0,
    close_time_ms BIGINT NOT NULL DEFAULT 0,
    close_reason TEXT NOT NULL,
    comments TEXT NOT NULL
);
