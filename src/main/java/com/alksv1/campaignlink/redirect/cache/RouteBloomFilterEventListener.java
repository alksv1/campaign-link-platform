package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.event.ShortLinkCreatedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Objects;

/**
 * 短链核心创建事件监听器：在事务提交后同步将新建短码写入 Redis BitMap 布隆过滤器。
 * <p>
 * 使用 {@link TransactionPhase#AFTER_COMMIT} 且 {@code fallbackExecution = true}，确保事务提交后、
 * 接口返回 HTTP 201 之前完成位图置位（避免假阴性 404），同时事务回滚不会污染位图；
 * 若写入发生异常仅记告警，绝不破坏已提交的创建接口响应。
 */
@Component
public class RouteBloomFilterEventListener {

    private static final Logger log = LoggerFactory.getLogger(RouteBloomFilterEventListener.class);

    private final RouteBloomFilter routeBloomFilter;

    public RouteBloomFilterEventListener(RouteBloomFilter routeBloomFilter) {
        this.routeBloomFilter = Objects.requireNonNull(routeBloomFilter, "routeBloomFilter must not be null");
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onShortLinkCreated(ShortLinkCreatedEvent event) {
        if (event == null) {
            return;
        }
        try {
            routeBloomFilter.add(event.shortCode());
        } catch (RuntimeException exception) {
            log.warn(
                    "短链创建后同步写入 Redis 布隆过滤器失败，已忽略以保障创建接口成功响应: shortLinkId={}, shortCode={}",
                    event.shortLinkId(),
                    event.shortCode(),
                    exception
            );
        }
    }
}
