CREATE TABLE click_event (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '点击事件 ID',
    campaign_id BIGINT NOT NULL COMMENT '所属活动 ID',
    tracking_link_id BIGINT NOT NULL COMMENT '所属短链 ID',
    short_code VARCHAR(32) NOT NULL COMMENT '命中的短码快照',
    channel VARCHAR(64) NOT NULL COMMENT '投放渠道快照',
    referer VARCHAR(512) NULL COMMENT '来源页面 Referer',
    user_agent VARCHAR(512) NULL COMMENT '客户端 User-Agent',
    client_ip VARCHAR(64) NULL COMMENT '客户端 IP',
    clicked_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '点击时间',
    PRIMARY KEY (id),
    KEY idx_click_event_campaign_clicked_at (campaign_id, clicked_at),
    KEY idx_click_event_campaign_channel (campaign_id, channel),
    KEY idx_click_event_tracking_link_id (tracking_link_id),
    CONSTRAINT fk_click_event_campaign
        FOREIGN KEY (campaign_id)
        REFERENCES campaign (id)
        ON DELETE RESTRICT
        ON UPDATE RESTRICT,
    CONSTRAINT fk_click_event_tracking_link
        FOREIGN KEY (tracking_link_id)
        REFERENCES tracking_link (id)
        ON DELETE RESTRICT
        ON UPDATE RESTRICT
) ENGINE=InnoDB
  DEFAULT CHARSET=utf8mb4
  COLLATE=utf8mb4_0900_ai_ci
  COMMENT='短链点击事件';
