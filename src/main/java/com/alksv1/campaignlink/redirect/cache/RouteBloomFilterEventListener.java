package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.trackinglink.event.TrackingLinkCreatedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * 短链创建事件监听器：同步将新建短码写入 Redis BitMap 布隆过滤器。
 * <p>
 * {@code TrackingLinkServiceImpl#create} 在单次尝试的 {@code TransactionTemplate} 成功提交后发布
 * {@link TrackingLinkCreatedEvent}，此处使用同步 {@link EventListener} 在 HTTP 201 返回前完成位图置位；
 * 由于布隆过滤器置位具备幂等单调特性且内置 fail-open 保护，即使发生异常也仅记告警，绝不破坏短链创建接口响应。
 */
@Component
public class RouteBloomFilterEventListener {

    private static final Logger log = LoggerFactory.getLogger(RouteBloomFilterEventListener.class);

    private final RouteBloomFilter routeBloomFilter;

    public RouteBloomFilterEventListener(RouteBloomFilter routeBloomFilter) {
        this.routeBloomFilter = Objects.requireNonNull(routeBloomFilter, "routeBloomFilter must not be null");
    }

    @EventListener
    public void onTrackingLinkCreated(TrackingLinkCreatedEvent event) {
        if (event == null) {
            return;
        }
        try {
            routeBloomFilter.add(event.shortCode());
        } catch (RuntimeException exception) {
            log.warn(
                    "短链创建后同步写入 Redis 布隆过滤器失败，已忽略以保障创建接口成功响应: trackingLinkId={}, shortCode={}",
                    event.trackingLinkId(),
                    event.shortCode(),
                    exception
            );
        }
    }
}
