package com.alksv1.campaignlink.stats.service;

import com.alksv1.campaignlink.stats.model.ClickStatsBatch;

/**
 * 分钟级点击聚合批次分发器抽象。
 *
 * <p>根据 {@code campaign-link.stats.rocketmq.enabled} 选择
 * {@code RocketMqClickBatchDispatcher}（异步投递至 RocketMQ）或
 * {@code DirectClickBatchDispatcher}（直接委派 {@link ClickStatsBatchService} 落库）。</p>
 */
public interface ClickBatchDispatcher {

    /**
     * 分发一个已聚合完成的分钟级点击统计批次。
     *
     * @param batch 待分发的点击聚合批次
     */
    void dispatch(ClickStatsBatch batch);
}
