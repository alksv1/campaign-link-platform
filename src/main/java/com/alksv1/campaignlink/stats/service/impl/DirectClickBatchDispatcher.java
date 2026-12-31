package com.alksv1.campaignlink.stats.service.impl;

import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.service.ClickBatchDispatcher;
import com.alksv1.campaignlink.stats.service.ClickStatsBatchService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * 本地直连批次分发器默认实现：直接委派给 {@link ClickStatsBatchService} 执行幂等批量入库。
 *
 * <p>仅在 {@code campaign-link.stats.rocketmq.enabled=false}（或缺省）时激活，避免与
 * {@link RocketMqClickBatchDispatcher} 产生 Bean 冲突。</p>
 */
@Service
@ConditionalOnProperty(
        prefix = "campaign-link.stats.rocketmq",
        name = "enabled",
        havingValue = "false",
        matchIfMissing = true
)
public class DirectClickBatchDispatcher implements ClickBatchDispatcher {

    private final ClickStatsBatchService clickStatsBatchService;

    public DirectClickBatchDispatcher(ClickStatsBatchService clickStatsBatchService) {
        this.clickStatsBatchService = Objects.requireNonNull(
                clickStatsBatchService,
                "clickStatsBatchService must not be null"
        );
    }

    @Override
    public void dispatch(ClickStatsBatch batch) {
        clickStatsBatchService.persistBatch(batch);
    }
}
