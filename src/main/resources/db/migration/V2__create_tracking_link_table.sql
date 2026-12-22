CREATE TABLE tracking_link (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '短链 ID',
    campaign_id BIGINT NOT NULL COMMENT '所属活动 ID',
    channel VARCHAR(64) NOT NULL COMMENT '投放渠道，同一渠道可有多条短链',
    short_code VARCHAR(64) COLLATE utf8mb4_bin NOT NULL COMMENT '全局唯一的短码，区分大小写',
    target_url VARCHAR(2048) NOT NULL COMMENT '该渠道短链的目标地址',
    status VARCHAR(32) NOT NULL DEFAULT 'DRAFT' COMMENT '短链状态，默认草稿',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '最后修改时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_tracking_link_short_code (short_code),
    KEY idx_tracking_link_campaign_id (campaign_id),
    CONSTRAINT fk_tracking_link_campaign
        FOREIGN KEY (campaign_id)
        REFERENCES campaign (id)
        ON DELETE RESTRICT
        ON UPDATE RESTRICT
) ENGINE=InnoDB
  DEFAULT CHARSET=utf8mb4
  COLLATE=utf8mb4_0900_ai_ci
  COMMENT='活动渠道短链';