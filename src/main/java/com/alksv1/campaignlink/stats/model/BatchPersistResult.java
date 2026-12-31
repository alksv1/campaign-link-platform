package com.alksv1.campaignlink.stats.model;

/**
 * 分钟级点击聚合批次落库结果。
 */
public enum BatchPersistResult {
    /**
     * 新批次去重通过并已原子写入分钟级聚合表。
     */
    APPLIED,
    /**
     * 批次 ID 已存在（重复投递），本次已安全跳过且不重复累加。
     */
    DUPLICATE_SKIPPED,
    /**
     * 批次内无聚合桶，未触发数据库写入。
     */
    EMPTY_SKIPPED
}
