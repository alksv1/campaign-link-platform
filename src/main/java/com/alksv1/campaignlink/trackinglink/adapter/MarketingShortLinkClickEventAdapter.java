package com.alksv1.campaignlink.trackinglink.adapter;

import com.alksv1.campaignlink.shortlink.event.ShortLinkClickEvent;
import com.alksv1.campaignlink.shortlink.service.ShortLinkClickEventPublisher;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.service.ClickEventRecorder;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.support.MarketingShortLinkStateResolver;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Objects;

/**
 * 营销域点击事件适配桥：消费短链核心发布的通用 {@link ShortLinkClickEvent}，
 * 过滤 {@code bizType == "MARKETING"} 并经本地有界 Caffeine 映射缓存解析
 * {@code shortCode -> (campaignId, trackingLinkId, channel)}（热路径零 DB 回源），
 * 随后委托既有 {@link ClickEventRecorder} 完成同步/异步聚合/RocketMQ 统计流水线。
 */
@Component
public class MarketingShortLinkClickEventAdapter implements ShortLinkClickEventPublisher {

    public static final String MARKETING_BIZ_TYPE = MarketingShortLinkStateResolver.MARKETING_BIZ_TYPE;

    private static final Logger log = LoggerFactory.getLogger(MarketingShortLinkClickEventAdapter.class);
    private static final long DEFAULT_CACHE_MAX_SIZE = 100_000L;
    private static final Duration DEFAULT_CACHE_TTL = Duration.ofHours(1);

    private final TrackingLinkMapper trackingLinkMapper;
    private final ClickEventRecorder clickEventRecorder;
    private final Cache<String, TrackingLinkBinding> bindingCache;

    @Autowired
    public MarketingShortLinkClickEventAdapter(
            TrackingLinkMapper trackingLinkMapper,
            ClickEventRecorder clickEventRecorder
    ) {
        this(trackingLinkMapper, clickEventRecorder, DEFAULT_CACHE_MAX_SIZE, DEFAULT_CACHE_TTL);
    }

    MarketingShortLinkClickEventAdapter(
            TrackingLinkMapper trackingLinkMapper,
            ClickEventRecorder clickEventRecorder,
            long cacheMaxSize,
            Duration cacheTtl
    ) {
        this.trackingLinkMapper = Objects.requireNonNull(trackingLinkMapper, "trackingLinkMapper must not be null");
        this.clickEventRecorder = Objects.requireNonNull(clickEventRecorder, "clickEventRecorder must not be null");
        this.bindingCache = Caffeine.newBuilder()
                .maximumSize(cacheMaxSize)
                .expireAfterAccess(cacheTtl)
                .build();
    }

    @Override
    public void publish(ShortLinkClickEvent event) {
        if (event == null || !MARKETING_BIZ_TYPE.equals(event.bizType())) {
            return;
        }
        String shortCode = event.shortCode();
        if (shortCode == null || shortCode.isBlank()) {
            return;
        }

        TrackingLinkBinding binding = resolveBinding(shortCode, event.bizId());
        if (binding == null) {
            log.debug(
                    "未找到营销短链绑定映射，跳过点击统计记录: shortCode={}, bizId={}",
                    shortCode,
                    event.bizId()
            );
            return;
        }

        clickEventRecorder.record(new ClickEventRecordCommand(
                binding.campaignId(),
                binding.trackingLinkId(),
                shortCode,
                binding.channel(),
                event.referer(),
                event.userAgent(),
                event.clientIp(),
                event.clickedAt()
        ));
    }

    public void cacheBinding(String shortCode, long campaignId, long trackingLinkId, String channel) {
        if (shortCode == null || shortCode.isBlank() || channel == null) {
            return;
        }
        bindingCache.put(shortCode, new TrackingLinkBinding(campaignId, trackingLinkId, channel));
    }

    public void evictBinding(String shortCode) {
        if (shortCode == null || shortCode.isBlank()) {
            return;
        }
        bindingCache.invalidate(shortCode);
    }

    public void clearCache() {
        bindingCache.invalidateAll();
    }

    private TrackingLinkBinding resolveBinding(String shortCode, String expectedBizId) {
        TrackingLinkBinding cached = bindingCache.getIfPresent(shortCode);
        if (cached != null && (expectedBizId == null || cached.bizId().equals(expectedBizId))) {
            return cached;
        }
        TrackingLink link = trackingLinkMapper.selectByShortCode(shortCode);
        if (link == null
                || !Objects.equals(shortCode, link.getShortCode())
                || link.getCampaignId() == null
                || link.getId() == null
                || link.getChannel() == null) {
            bindingCache.invalidate(shortCode);
            return null;
        }
        TrackingLinkBinding loaded = new TrackingLinkBinding(
                link.getCampaignId(),
                link.getId(),
                link.getChannel()
        );
        bindingCache.put(shortCode, loaded);
        return loaded;
    }

    public record TrackingLinkBinding(long campaignId, String bizId, long trackingLinkId, String channel) {
        public TrackingLinkBinding(long campaignId, long trackingLinkId, String channel) {
            this(campaignId, Long.toString(campaignId), trackingLinkId, channel);
        }
    }
}
