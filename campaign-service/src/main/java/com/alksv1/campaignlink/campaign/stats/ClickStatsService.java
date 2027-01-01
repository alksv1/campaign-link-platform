package com.alksv1.campaignlink.campaign.stats;

import com.alksv1.campaignlink.campaign.link.LinkBindings;
import com.alksv1.campaignlink.campaign.stats.ClickStatsMapper.Bucket;
import com.alksv1.campaignlink.campaign.stats.ClickStatsMapper.Count;
import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.TreeMap;

@Service
public class ClickStatsService {
    private static final Logger log = LoggerFactory.getLogger(ClickStatsService.class);
    private static final Comparator<Bucket> LOCK_ORDER = Comparator.comparingLong(Bucket::campaignId)
            .thenComparing(Bucket::shortCode).thenComparing(Bucket::minute)
            .thenComparing(Bucket::device).thenComparing(Bucket::browser);

    private final LinkBindings bindings;
    private final ClickStatsMapper mapper;
    private final String appId;

    public ClickStatsService(LinkBindings bindings, ClickStatsMapper mapper, @Value("${campaign.app-id}") String appId) {
        this.bindings = bindings;
        this.mapper = mapper;
        this.appId = appId;
    }

    @Transactional
    public void consume(ClickStatsBatchMessage batch) {
        if (!"MARKETING".equals(batch.bizType()) || !appId.equals(batch.appId()) || mapper.claim(batch.batchId()) == 0) {
            return;
        }
        var counts = new TreeMap<Bucket, Long>(LOCK_ORDER);
        for (var item : batch.items()) {
            var binding = bindings.resolve(item.shortCode());
            if (binding == null || !Long.toString(binding.campaignId()).equals(item.bizId())) {
                log.warn("Missing or inconsistent binding for {} in batch {}", item.shortCode(), batch.batchId());
                continue;
            }
            var key = new Bucket(binding.campaignId(), item.shortCode(), binding.channel(), item.statMinute(),
                    item.deviceType(), item.browserType());
            counts.merge(key, item.clickCount(), Math::addExact);
        }
        if (!counts.isEmpty()) {
            mapper.upsert(counts.entrySet().stream().map(e -> new Count(e.getKey(), e.getValue())).toList());
        }
    }
}
