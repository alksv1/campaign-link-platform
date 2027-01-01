package com.alksv1.campaignlink.stats.service.impl;

import com.alksv1.campaignlink.stats.mapper.ClickBatchDedupMapper;
import com.alksv1.campaignlink.stats.mapper.ClickStatsMinuteMapper;
import com.alksv1.campaignlink.stats.model.BatchPersistResult;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.service.ClickStatsBatchService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 分钟级点击聚合批次持久化默认实现。
 *
 * <p>采用「单事务去重 + 确定性顺序分块 UPSERT」保证消费/落库幂等与并发安全：
 * <ol>
 *   <li>批次内相同唯一键的桶先合并求和，并按 {@code (campaignId, trackingLinkId, channel, statMinute, deviceType, browserType)}
 *       全局一致升序排列，以一致的加锁顺序降低并发批量写入在 MySQL InnoDB 索引上的死锁概率；</li>
 *   <li>与 {@code click_stats_minute} 批量 UPSERT 置于同一事务内先执行 {@code INSERT IGNORE INTO click_batch_dedup}，
 *       返回 {@code 0} 表示重复批次立即跳过，若后续 UPSERT 发生异常则两表同步回滚，保证同一 {@code batchId} 重试可正常成功；</li>
 *   <li>按固定分块大小（默认 {@value #UPSERT_CHUNK_SIZE} 条/SQL）拆分写入，控制单条 SQL 体积与行锁持有时长。</li>
 * </ol></p>
 */
@Service
public class ClickStatsBatchServiceImpl implements ClickStatsBatchService {

    public static final String BATCH_PERSIST_METRIC = "campaignlink.stats.batch.persist";
    public static final String BATCH_CLICKS_PERSISTED_METRIC = "campaignlink.stats.batch.clicks.persisted";
    public static final int UPSERT_CHUNK_SIZE = 500;

    private final ClickBatchDedupMapper clickBatchDedupMapper;
    private final ClickStatsMinuteMapper clickStatsMinuteMapper;
    private final Counter appliedCounter;
    private final Counter duplicateCounter;
    private final Counter emptyCounter;
    private final Counter clicksPersistedCounter;

    public ClickStatsBatchServiceImpl(
            ClickBatchDedupMapper clickBatchDedupMapper,
            ClickStatsMinuteMapper clickStatsMinuteMapper,
            MeterRegistry meterRegistry
    ) {
        this.clickBatchDedupMapper = clickBatchDedupMapper;
        this.clickStatsMinuteMapper = clickStatsMinuteMapper;
        // 构造时预注册全部标签组合，确保 /actuator/metrics 立即暴露完整观测指标
        this.appliedCounter = Counter.builder(BATCH_PERSIST_METRIC)
                .description("Number of click stats batch persist attempts")
                .tag("result", "applied")
                .register(meterRegistry);
        this.duplicateCounter = Counter.builder(BATCH_PERSIST_METRIC)
                .description("Number of click stats batch persist attempts")
                .tag("result", "duplicate")
                .register(meterRegistry);
        this.emptyCounter = Counter.builder(BATCH_PERSIST_METRIC)
                .description("Number of click stats batch persist attempts")
                .tag("result", "empty")
                .register(meterRegistry);
        this.clicksPersistedCounter = Counter.builder(BATCH_CLICKS_PERSISTED_METRIC)
                .description("Total clicks persisted via minute-level stats batches")
                .register(meterRegistry);
    }

    @Override
    @Transactional
    public BatchPersistResult persistBatch(ClickStatsBatch batch) {
        if (batch == null) {
            throw new IllegalArgumentException("batch must not be null");
        }
        if (batch.buckets().isEmpty()) {
            emptyCounter.increment();
            return BatchPersistResult.EMPTY_SKIPPED;
        }

        // 利用 TreeMap 合并同键计数并按与 utf8mb4_0900_ai_ci 一致的顺序排序，降低并发批量 UPSERT 的死锁概率
        TreeMap<BucketKey, Long> mergedByKey = new TreeMap<>();
        long totalClicks = 0L;
        for (ClickStatsBucket bucket : batch.buckets()) {
            BucketKey key = BucketKey.from(bucket);
            mergedByKey.merge(key, bucket.clickCount(), Math::addExact);
            totalClicks = Math.addExact(totalClicks, bucket.clickCount());
        }

        List<ClickStatsBucket> mergedBuckets = new ArrayList<>(mergedByKey.size());
        for (Map.Entry<BucketKey, Long> entry : mergedByKey.entrySet()) {
            mergedBuckets.add(entry.getKey().toBucket(entry.getValue()));
        }

        // 单事务内先写去重表：返回 0 说明该 batchId 已落库，直接跳过防止重复累加；
        // 若后续分块 UPSERT 抛出运行时异常，Spring 事务将同步回滚去重记录，保证重试幂等可恢复
        int inserted = clickBatchDedupMapper.insertIgnore(batch.batchId(), mergedBuckets.size(), totalClicks);
        if (inserted == 0) {
            duplicateCounter.increment();
            return BatchPersistResult.DUPLICATE_SKIPPED;
        }

        // 按固定上限分块执行批量 UPSERT，控制单条 SQL 大小与事务锁范围
        for (int fromIndex = 0; fromIndex < mergedBuckets.size(); fromIndex += UPSERT_CHUNK_SIZE) {
            int toIndex = Math.min(fromIndex + UPSERT_CHUNK_SIZE, mergedBuckets.size());
            clickStatsMinuteMapper.batchUpsert(mergedBuckets.subList(fromIndex, toIndex));
        }

        appliedCounter.increment();
        clicksPersistedCounter.increment(totalClicks);
        return BatchPersistResult.APPLIED;
    }

    private record BucketKey(
            Long campaignId,
            Long trackingLinkId,
            String channel,
            LocalDateTime statMinute,
            String deviceType,
            String browserType
    ) implements Comparable<BucketKey> {

        private static final Comparator<BucketKey> COMPARATOR = Comparator
                .comparing(BucketKey::campaignId)
                .thenComparing(BucketKey::trackingLinkId)
                .thenComparing(BucketKey::channel, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(BucketKey::channel)
                .thenComparing(BucketKey::statMinute)
                .thenComparing(BucketKey::deviceType, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(BucketKey::browserType, String.CASE_INSENSITIVE_ORDER);

        static BucketKey from(ClickStatsBucket bucket) {
            return new BucketKey(
                    bucket.campaignId(),
                    bucket.trackingLinkId(),
                    bucket.channel(),
                    bucket.statMinute(),
                    bucket.deviceType(),
                    bucket.browserType()
            );
        }

        ClickStatsBucket toBucket(long clickCount) {
            return new ClickStatsBucket(
                    campaignId,
                    trackingLinkId,
                    channel,
                    statMinute,
                    deviceType,
                    browserType,
                    clickCount
            );
        }

        @Override
        public int compareTo(BucketKey other) {
            return COMPARATOR.compare(this, other);
        }
    }
}
