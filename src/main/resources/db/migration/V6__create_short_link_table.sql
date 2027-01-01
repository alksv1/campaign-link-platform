ALTER TABLE campaign
    ADD COLUMN sync_version BIGINT NOT NULL DEFAULT 0 COMMENT '短链核心同步单调递增版本号';

UPDATE campaign
SET sync_version = ban_version
WHERE ban_version > 0;

CREATE TABLE short_link (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '短链核心 ID',
    short_code VARCHAR(32) COLLATE utf8mb4_bin NOT NULL COMMENT '全局唯一短码，区分大小写',
    target_url VARCHAR(2048) NOT NULL COMMENT '目标落地页地址',
    status VARCHAR(32) NOT NULL COMMENT '短链核心状态：ACTIVE / DISABLED / BLOCKED',
    status_reason VARCHAR(64) NULL COMMENT '调用方透传的不可用原因码（可选）',
    valid_from DATETIME(3) NULL COMMENT '生效开始时间（NULL 表示立即生效）',
    valid_until DATETIME(3) NULL COMMENT '失效截止时间（NULL 表示永不过期）',
    app_id VARCHAR(64) NOT NULL DEFAULT 'campaign-link' COMMENT '接入应用标识',
    biz_type VARCHAR(64) NOT NULL COMMENT '业务类型，如 MARKETING',
    biz_id VARCHAR(128) NOT NULL COMMENT '业务归属对象 ID，如活动 ID 字符串',
    sync_version BIGINT NOT NULL DEFAULT 0 COMMENT '业务侧批量同步单调递增版本号',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '最后修改时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_short_link_short_code (short_code),
    KEY idx_short_link_biz (biz_type, biz_id)
) ENGINE=InnoDB
  DEFAULT CHARSET=utf8mb4
  COLLATE=utf8mb4_0900_ai_ci
  COMMENT='通用短链核心路由表';

INSERT INTO short_link (
    short_code,
    target_url,
    status,
    status_reason,
    valid_from,
    valid_until,
    app_id,
    biz_type,
    biz_id,
    sync_version,
    created_at,
    updated_at
)
SELECT
    tl.short_code,
    tl.target_url,
    CASE
        WHEN c.status = 'BLOCKED' THEN 'BLOCKED'
        WHEN tl.status <> 'ACTIVE' THEN 'DISABLED'
        WHEN c.status <> 'ACTIVE' THEN 'DISABLED'
        ELSE 'ACTIVE'
    END,
    CASE
        WHEN c.status = 'BLOCKED' THEN 'CAMPAIGN_BLOCKED'
        WHEN tl.status = 'DRAFT' THEN 'TRACKING_LINK_NOT_ACTIVE'
        WHEN tl.status = 'PAUSED' THEN 'TRACKING_LINK_PAUSED'
        WHEN tl.status = 'DISABLED' THEN 'TRACKING_LINK_DISABLED'
        WHEN tl.status <> 'ACTIVE' THEN 'TRACKING_LINK_UNAVAILABLE'
        WHEN c.status = 'DRAFT' THEN 'CAMPAIGN_NOT_ACTIVE'
        WHEN c.status = 'PAUSED' THEN 'CAMPAIGN_PAUSED'
        WHEN c.status = 'ENDED' THEN 'CAMPAIGN_ENDED'
        WHEN c.status = 'BANNED' THEN 'CAMPAIGN_BANNED'
        WHEN c.status <> 'ACTIVE' THEN 'CAMPAIGN_UNAVAILABLE'
        ELSE NULL
    END,
    c.start_at,
    c.end_at,
    'campaign-link',
    'MARKETING',
    TRIM(CAST(tl.campaign_id AS CHAR(128))),
    c.sync_version,
    tl.created_at,
    CASE
        WHEN tl.updated_at >= c.updated_at THEN tl.updated_at
        ELSE c.updated_at
    END
FROM tracking_link tl
INNER JOIN campaign c ON c.id = tl.campaign_id;
