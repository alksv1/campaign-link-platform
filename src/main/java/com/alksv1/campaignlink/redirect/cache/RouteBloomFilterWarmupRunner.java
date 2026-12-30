package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * 应用启动布隆过滤器预热器。
 * <p>
 * 启动时按主键游标分页（{@code WHERE id > afterId ORDER BY id ASC LIMIT batchSize}，每页 O(1) 索引扫描，避免深分页
 * {@code OFFSET} 退化）从数据库批量读取存量短码并写入 Redis BitMap；全部加载成功（或空库且确认 Redis 连通）后才调用
 * {@link RouteBloomFilter#markReady()} 写入 Redis 就绪哨兵键并开启拦截。若预热期间数据库、Redis 或哨兵键写入异常，
 * 捕获并记录告警，保持 {@code ready = false}（fail-open），既不阻塞应用启动，也不误拦任何已有短链。
 */
@Component
public class RouteBloomFilterWarmupRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RouteBloomFilterWarmupRunner.class);

    private final TrackingLinkMapper trackingLinkMapper;
    private final RouteBloomFilter routeBloomFilter;
    private final BloomFilterProperties properties;

    public RouteBloomFilterWarmupRunner(
            TrackingLinkMapper trackingLinkMapper,
            RouteBloomFilter routeBloomFilter,
            BloomFilterProperties properties
    ) {
        this.trackingLinkMapper = Objects.requireNonNull(trackingLinkMapper, "trackingLinkMapper must not be null");
        this.routeBloomFilter = Objects.requireNonNull(routeBloomFilter, "routeBloomFilter must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.enabled() || !properties.warmupOnStartup()) {
            return;
        }

        int batchSize = properties.warmupBatchSize();
        long afterId = 0L;
        long loadedCount = 0L;
        int batchCount = 0;

        try {
            while (true) {
                List<TrackingLink> page = trackingLinkMapper.selectShortCodePageAfterId(afterId, batchSize);
                if (page == null || page.isEmpty()) {
                    break;
                }

                List<String> shortCodes = page.stream()
                        .map(TrackingLink::getShortCode)
                        .filter(code -> code != null && !code.isBlank())
                        .toList();
                if (!shortCodes.isEmpty() && !routeBloomFilter.addAll(shortCodes)) {
                    log.warn(
                            "启动预热 Redis 布隆过滤器中断（Redis 写入失败），保持 fail-open（not_ready）状态: key={}, loadedCount={}, lastAfterId={}",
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
                    break;
                }
                afterId = lastId;
                if (page.size() < batchSize) {
                    break;
                }
            }

            if (loadedCount == 0L && !routeBloomFilter.checkConnectivity()) {
                log.warn(
                        "启动预热 Redis 布隆过滤器时数据库无存量短码且 Redis 不可达，保持 fail-open（not_ready）状态: key={}",
                        properties.key()
                );
                return;
            }

            if (!routeBloomFilter.markReady()) {
                log.warn(
                        "启动预热 Redis 布隆过滤器写入就绪哨兵键失败，保持 fail-open（not_ready）状态: key={}, loadedCount={}",
                        properties.key(),
                        loadedCount
                );
                return;
            }
            log.info(
                    "启动预热 Redis 布隆过滤器完成: key={}, loadedCount={}, batches={}, bitSize={}, hashFunctions={}",
                    properties.key(),
                    loadedCount,
                    batchCount,
                    routeBloomFilter.bitSize(),
                    routeBloomFilter.hashFunctions()
            );
        } catch (RuntimeException exception) {
            log.warn(
                    "启动预热 Redis 布隆过滤器失败，保持 fail-open（not_ready）状态以保障应用正常启动: key={}, loadedCount={}",
                    properties.key(),
                    loadedCount,
                    exception
            );
        }
    }
}
