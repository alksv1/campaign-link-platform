package com.alksv1.campaignlink.stats.service;

import com.alksv1.campaignlink.stats.model.BatchPersistResult;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;

/**
 * 分钟级点击聚合批次持久化服务。
 */
public interface ClickStatsBatchService {

    /**
     * 在单事务内以 batchId 幂等去重并按确定性顺序批量累加写入分钟级聚合表。
     *
     * @param batch 待落库的聚合批次
     * @return 落库结果（已应用 / 重复跳过 / 空批次跳过）
     */
    BatchPersistResult persistBatch(ClickStatsBatch batch);
}
