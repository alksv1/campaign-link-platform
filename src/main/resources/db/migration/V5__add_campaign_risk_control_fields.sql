ALTER TABLE campaign
    ADD COLUMN ban_version BIGINT NOT NULL DEFAULT 0 COMMENT '风控封禁单调递增版本号';

ALTER TABLE campaign
    ADD COLUMN block_reason VARCHAR(255) NULL COMMENT '风控封禁原因（status=BLOCKED 时有值）';

ALTER TABLE campaign
    ADD COLUMN blocked_at DATETIME(3) NULL COMMENT '风控封禁时间';
