package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
public class RouteBloomFilterWarmupRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RouteBloomFilterWarmupRunner.class);

    private final ShortLinkMapper shortLinkMapper;
    private final RouteBloomFilter routeBloomFilter;
    private final BloomFilterProperties properties;
    private final ScheduledExecutorService recoveryExecutor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("route-bloom-recovery").factory()
    );

    public RouteBloomFilterWarmupRunner(
            ShortLinkMapper shortLinkMapper,
            RouteBloomFilter routeBloomFilter,
            BloomFilterProperties properties
    ) {
        this.shortLinkMapper = Objects.requireNonNull(shortLinkMapper, "shortLinkMapper must not be null");
        this.routeBloomFilter = Objects.requireNonNull(routeBloomFilter, "routeBloomFilter must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public void run(ApplicationArguments args) {
        if (properties.enabled() && properties.warmupOnStartup()) {
            warmup("startup");
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    void startRecovery() {
        if (properties.enabled()) {
            long interval = properties.recoveryIntervalMs();
            recoveryExecutor.scheduleWithFixedDelay(this::recover, interval, interval, TimeUnit.MILLISECONDS);
        }
    }

    @PreDestroy
    void stopRecovery() {
        recoveryExecutor.shutdownNow();
    }

    void recover() {
        if (!properties.enabled() || (routeBloomFilter.isReady() && !routeBloomFilter.isDirty())) {
            return;
        }
        warmup("recovery");
    }

    private void warmup(String trigger) {
        int batchSize = properties.warmupBatchSize();
        long afterId = 0L;
        long loadedCount = 0L;
        int batchCount = 0;

        try {
            if (!routeBloomFilter.beginWarmup()) {
                return;
            }
            while (!Thread.currentThread().isInterrupted()) {
                List<ShortLink> page = shortLinkMapper.selectShortCodePageAfterId(afterId, batchSize);
                if (page.isEmpty()) {
                    break;
                }

                List<String> shortCodes = page.stream()
                        .map(ShortLink::getShortCode)
                        .filter(code -> code != null && !code.isBlank())
                        .toList();
                if (!shortCodes.isEmpty() && !routeBloomFilter.addAll(shortCodes)) {
                    log.warn(
                            "Redis Bloom warmup interrupted due to Redis write failure; staying fail-open: trigger={}, key={}, loadedCount={}, lastAfterId={}",
                            trigger,
                            properties.key(),
                            loadedCount,
                            afterId
                    );
                    return;
                }

                loadedCount += shortCodes.size();
                batchCount++;

                Long lastId = page.getLast().getId();
                if (lastId == null || lastId <= afterId) {
                    log.warn("Bloom warmup cursor did not advance; aborting readiness publish: key={}, afterId={}", properties.key(), afterId);
                    return;
                }
                afterId = lastId;
                if (page.size() < batchSize) {
                    break;
                }
            }

            if (Thread.currentThread().isInterrupted()) {
                return;
            }

            if (!routeBloomFilter.markReady()) {
                log.warn(
                        "Redis Bloom warmup did not publish ready state; staying fail-open: trigger={}, key={}, loadedCount={}",
                        trigger,
                        properties.key(),
                        loadedCount
                );
                return;
            }
            log.info(
                    "Redis Bloom filter warmup completed: trigger={}, key={}, loadedCount={}, batches={}, bitSize={}, hashFunctions={}",
                    trigger,
                    properties.key(),
                    loadedCount,
                    batchCount,
                    routeBloomFilter.bitSize(),
                    routeBloomFilter.hashFunctions()
            );
        } catch (RuntimeException exception) {
            log.warn(
                    "Redis Bloom filter warmup failed; staying fail-open: trigger={}, key={}, loadedCount={}",
                    trigger,
                    properties.key(),
                    loadedCount,
                    exception
            );
        }
    }
}
