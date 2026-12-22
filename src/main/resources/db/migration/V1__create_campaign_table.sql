CREATE TABLE campaign (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '活动 ID',
    name VARCHAR(128) NOT NULL COMMENT '活动名称，允许同名',
    status VARCHAR(32) NOT NULL DEFAULT 'DRAFT' COMMENT '活动状态，默认草稿',
    start_at DATETIME(3) NULL COMMENT '活动开始时间',
    end_at DATETIME(3) NULL COMMENT '活动结束时间',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '最后修改时间',
    PRIMARY KEY (id),
    KEY idx_campaign_status (status)
) ENGINE=InnoDB
  DEFAULT CHARSET=utf8mb4
  COLLATE=utf8mb4_0900_ai_ci
  COMMENT='营销活动';