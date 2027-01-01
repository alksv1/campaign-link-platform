package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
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

/**
 * 应用启动及运行时故障恢复共用的布隆过滤器预热器。
 * <p>
 * 启动时按主键游标分页（{@code WHERE id > afterId ORDER BY id ASC LIMIT batchSize}，每页 O(1) 索引扫描，避免深分页
 * {@code OFFSET} 退化）从 {@code short_link} 表批量读取存量短码并写入 Redis BitMap；全部加载成功（或空库且确认 Redis 连通）后才调用
 * {@link RouteBloomFilter#markReady()} 写入 Redis 就绪哨兵键并开启拦截。若预热期间数据库、Redis 或哨兵键写入异常，
 * 捕获并记录告警，保持 {@code ready = false}（fail-open），既不阻塞应用启动，也不误拦任何已有短链。
 */
@Component
public class RouteBloomFilterWarmupRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RouteBloomFilterWarmupRunner.class);

    private final ShortLinkCoreService shortLinkCoreService;
    private final RouteBloomFilter routeBloomFilter;
    private final BloomFilterProperties properties;
    private final ScheduledExecutorService recoveryExecutor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("route-bloom-recovery").factory());

    public RouteBloomFilterWarmupRunner(
            ShortLinkCoreService shortLinkCoreService,
            RouteBloomFilter routeBloomFilter,
            BloomFilterProperties properties
    ) {
        this.shortLinkCoreService = Objects.requireNonNull(
                shortLinkCoreService,
                "shortLinkCoreService must not be null"
        );
        this.routeBloomFilter = Objects.requireNonNull(routeBloomFilter, "routeBloomFilter must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public void run(ApplicationArguments args) {
        if (properties.enabled() && properties.warmupOnStartup()) {
            warmup("启动");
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
        warmup("恢复");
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
                List<ShortLink> page = shortLinkCoreService.findShortCodePageAfterId(afterId, batchSize);
                if (page.isEmpty()) {
                    break;
                }

                List<String> shortCodes = page.stream()
                        .map(ShortLink::getShortCode)
                        .filter(code -> code != null && !code.isBlank())
                        .toList();
                if (!shortCodes.isEmpty() && !routeBloomFilter.addAll(shortCodes)) {
                    log.warn(
                            "预热 Redis 布隆过滤器中断（Redis 写入失败），保持 fail-open（not_ready）状态: key={}, loadedCount={}, lastAfterId={}",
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
                    log.warn("布隆过滤器预热游标未推进，取消发布: key={}, afterId={}", properties.key(), afterId);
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
                        "预热 Redis 布隆过滤器未发布就绪状态，保持 fail-open（not_ready）状态: key={}, loadedCount={}",
                        properties.key(),
                        loadedCount
                );
                return;
            }
            log.info(
                    "{}预热 Redis 布隆过滤器完成: key={}, loadedCount={}, batches={}, bitSize={}, hashFunctions={}",
                    trigger,
                    properties.key(),
                    loadedCount,
                    batchCount,
                    routeBloomFilter.bitSize(),
                    routeBloomFilter.hashFunctions()
            );
        } catch (RuntimeException exception) {
            log.warn(
                    "预热 Redis 布隆过滤器失败，保持 fail-open（not_ready）状态: key={}, loadedCount={}",
                    properties.key(),
                    loadedCount,
                    exception
            );
        }
    }
}
