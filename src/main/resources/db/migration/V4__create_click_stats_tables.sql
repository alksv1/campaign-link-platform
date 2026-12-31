CREATE TABLE click_stats_minute (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '分钟聚合统计 ID',
    campaign_id BIGINT NOT NULL COMMENT '所属活动 ID',
    tracking_link_id BIGINT NOT NULL COMMENT '所属短链 ID',
    channel VARCHAR(64) NOT NULL COMMENT '投放渠道',
    stat_minute DATETIME NOT NULL COMMENT 'UTC 分钟时间桶（截断至 HH:mm:00）',
    device_type VARCHAR(32) NOT NULL DEFAULT 'UNKNOWN' COMMENT '设备类型',
    browser_type VARCHAR(32) NOT NULL DEFAULT 'UNKNOWN' COMMENT '浏览器类型',
    click_count BIGINT NOT NULL DEFAULT 0 COMMENT '该分钟桶内累计点击数',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
        ON UPDATE CURRENT_TIMESTAMP COMMENT '最后更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_click_stats_minute_bucket (campaign_id, tracking_link_id, channel, stat_minute, device_type, browser_type),
    KEY idx_click_stats_minute_campaign_channel (campaign_id, channel),
    KEY idx_click_stats_minute_campaign_minute (campaign_id, stat_minute),
    CONSTRAINT fk_click_stats_minute_campaign
        FOREIGN KEY (campaign_id)
        REFERENCES campaign (id)
        ON DELETE RESTRICT
        ON UPDATE RESTRICT,
    CONSTRAINT fk_click_stats_minute_tracking_link
        FOREIGN KEY (tracking_link_id)
        REFERENCES tracking_link (id)
        ON DELETE RESTRICT
        ON UPDATE RESTRICT
) ENGINE=InnoDB
  DEFAULT CHARSET=utf8mb4
  COLLATE=utf8mb4_0900_ai_ci
  COMMENT='短链点击分钟级预聚合统计';

CREATE TABLE click_batch_dedup (
    batch_id VARCHAR(64) NOT NULL COMMENT '全局唯一批次 ID（用于消费与落库幂等去重）',
    item_count INT NOT NULL COMMENT '批次内合并后的聚合桶数量',
    total_clicks BIGINT NOT NULL COMMENT '批次内累计点击总数',
    processed_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '批次落库处理时间',
    PRIMARY KEY (batch_id),
    KEY idx_click_batch_dedup_processed_at (processed_at)
) ENGINE=InnoDB
  DEFAULT CHARSET=utf8mb4
  COLLATE=utf8mb4_0900_ai_ci
  COMMENT='点击聚合批次幂等去重表';
