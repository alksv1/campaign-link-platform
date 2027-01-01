CREATE TABLE short_link (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT 'Short link ID',
    request_id VARCHAR(64) NOT NULL COMMENT 'Caller idempotency request ID',
    short_code VARCHAR(64) COLLATE utf8mb4_bin NOT NULL COMMENT 'Case-sensitive 8-char Base62 short code',
    target_url VARCHAR(2048) NOT NULL COMMENT 'Normalized ASCII http/https target URL',
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'Link own status: ACTIVE or DISABLED',
    policy_status VARCHAR(16) NOT NULL DEFAULT 'NORMAL' COMMENT 'Upstream business policy status: NORMAL or BLOCKED',
    valid_from DATETIME NULL COMMENT 'Optional link validity start',
    valid_until DATETIME NULL COMMENT 'Optional link validity end',
    policy_valid_from DATETIME NULL COMMENT 'Optional business policy validity start',
    policy_valid_until DATETIME NULL COMMENT 'Optional business policy validity end',
    app_id VARCHAR(64) NOT NULL DEFAULT 'default' COMMENT 'Tenant or application identifier',
    biz_type VARCHAR(64) NOT NULL COMMENT 'Upstream business domain type',
    biz_id VARCHAR(128) NOT NULL COMMENT 'Upstream business entity ID',
    sync_version BIGINT NOT NULL DEFAULT 0 COMMENT 'Monotonic policy sync version',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT 'Creation timestamp',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT 'Last update timestamp',
    PRIMARY KEY (id),
    UNIQUE KEY uk_short_link_request_id (request_id),
    UNIQUE KEY uk_short_link_short_code (short_code),
    KEY idx_short_link_biz_scope (app_id, biz_type, biz_id)
) ENGINE=InnoDB
  DEFAULT CHARSET=utf8mb4
  COLLATE=utf8mb4_0900_ai_ci
  COMMENT='Standalone short link routing table';
