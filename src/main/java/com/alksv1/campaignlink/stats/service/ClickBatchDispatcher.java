package com.alksv1.campaignlink.stats.service;

import com.alksv1.campaignlink.stats.model.ClickStatsBatch;

/**
 * 分钟级点击聚合批次分发器抽象。
 *
 * <p>默认本地实现直接委派给 {@link ClickStatsBatchService} 落库；
 * 后续切片可替换为 RocketMQ 等异步消息分发实现，而无需修改上游聚合器。</p>
 */
public interface ClickBatchDispatcher {

    /**
     * 分发一个已聚合完成的分钟级点击统计批次。
     *
     * @param batch 待分发的点击聚合批次
     */
    void dispatch(ClickStatsBatch batch);
}
