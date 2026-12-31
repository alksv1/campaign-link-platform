package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.mapper.ClickBatchDedupMapper;
import com.alksv1.campaignlink.stats.mapper.ClickStatsMinuteMapper;
import com.alksv1.campaignlink.stats.model.BatchPersistResult;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.service.ClickStatsBatchService;
import com.alksv1.campaignlink.stats.service.impl.ClickStatsBatchServiceImpl;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ClickStatsBatchServiceTest {

    @Nested
    class ValidationAndDeterministicOrderingUnitTests {

        @Test
        void validatesAndNormalizesBucketFields() {
            LocalDateTime unaligned = LocalDateTime.of(2026, 6, 15, 14, 25, 47, 987_654_321);
            ClickStatsBucket normalized = new ClickStatsBucket(
                    1L,
                    2L,
                    "  wechat  ",
                    unaligned,
                    "  mobile ",
                    "   ",
                    5L
            );

            assertThat(normalized.channel()).isEqualTo("wechat");
            assertThat(normalized.statMinute()).isEqualTo(LocalDateTime.of(2026, 6, 15, 14, 25, 0));
            assertThat(normalized.deviceType()).isEqualTo("MOBILE");
            assertThat(normalized.browserType()).isEqualTo(ClickStatsBucket.UNKNOWN_DIMENSION);
            assertThat(normalized.clickCount()).isEqualTo(5L);

            ClickStatsBucket nullDims = new ClickStatsBucket(
                    1L,
                    2L,
                    "douyin",
                    unaligned,
                    null,
                    null,
                    1L
            );
            assertThat(nullDims.deviceType()).isEqualTo("UNKNOWN");
            assertThat(nullDims.browserType()).isEqualTo("UNKNOWN");

            String longDevice = "d".repeat(50);
            String surrogateBrowser = "b".repeat(ClickStatsBucket.MAX_BROWSER_TYPE_LENGTH - 1) + "\uD83D\uDE00tail";
            ClickStatsBucket truncated = new ClickStatsBucket(
                    1L,
                    2L,
                    "weibo",
                    unaligned,
                    longDevice,
                    surrogateBrowser,
                    2L
            );
            assertThat(truncated.deviceType())
                    .hasSize(ClickStatsBucket.MAX_DEVICE_TYPE_LENGTH)
                    .isEqualTo("D".repeat(ClickStatsBucket.MAX_DEVICE_TYPE_LENGTH));
            assertThat(truncated.browserType())
                    .hasSize(ClickStatsBucket.MAX_BROWSER_TYPE_LENGTH - 1)
                    .isEqualTo("B".repeat(ClickStatsBucket.MAX_BROWSER_TYPE_LENGTH - 1));

            assertThatThrownBy(() -> new ClickStatsBucket(null, 2L, "wechat", unaligned, null, null, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBucket(0L, 2L, "wechat", unaligned, null, null, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBucket(1L, null, "wechat", unaligned, null, null, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBucket(1L, 0L, "wechat", unaligned, null, null, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBucket(1L, 2L, null, unaligned, null, null, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBucket(1L, 2L, "   ", unaligned, null, null, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBucket(1L, 2L, "c".repeat(65), unaligned, null, null, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBucket(1L, 2L, "wechat", null, null, null, 1L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBucket(1L, 2L, "wechat", unaligned, null, null, 0L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBucket(1L, 2L, "wechat", unaligned, null, null, -3L))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void validatesBatchFieldsAndCreatesDefensiveCopy() {
            LocalDateTime minute = LocalDateTime.of(2026, 6, 15, 14, 0, 0);
            ClickStatsBucket bucket = new ClickStatsBucket(1L, 2L, "wechat", minute, "MOBILE", "CHROME", 1L);
            List<ClickStatsBucket> mutable = new ArrayList<>();
            mutable.add(bucket);

            ClickStatsBatch batch = new ClickStatsBatch("  batch-001  ", mutable);
            mutable.clear();

            assertThat(batch.batchId()).isEqualTo("batch-001");
            assertThat(batch.buckets()).containsExactly(bucket);
            assertThatThrownBy(() -> batch.buckets().add(bucket))
                    .isInstanceOf(UnsupportedOperationException.class);

            assertThatThrownBy(() -> new ClickStatsBatch(null, List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBatch("   ", List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBatch("b".repeat(65), List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ClickStatsBatch("batch-002", null))
                    .isInstanceOf(IllegalArgumentException.class);

            List<ClickStatsBucket> withNull = new ArrayList<>();
            withNull.add(null);
            assertThatThrownBy(() -> new ClickStatsBatch("batch-003", withNull))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void returnsEmptySkippedWithZeroDatabaseCallsAndRejectsNullBatch() {
            ClickBatchDedupMapper dedupMapper = mock(ClickBatchDedupMapper.class);
            ClickStatsMinuteMapper minuteMapper = mock(ClickStatsMinuteMapper.class);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            ClickStatsBatchServiceImpl service = new ClickStatsBatchServiceImpl(dedupMapper, minuteMapper, registry);

            assertThatThrownBy(() -> service.persistBatch(null))
                    .isInstanceOf(IllegalArgumentException.class);

            BatchPersistResult result = service.persistBatch(new ClickStatsBatch("empty-batch-001", List.of()));

            assertThat(result).isEqualTo(BatchPersistResult.EMPTY_SKIPPED);
            verifyNoInteractions(dedupMapper, minuteMapper);
            assertThat(registry.get(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC)
                    .tag("result", "empty").counter().count()).isEqualTo(1.0);
            assertThat(registry.get(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC)
                    .counter().count()).isZero();
        }

        @Test
        @SuppressWarnings("unchecked")
        void mergesDuplicateKeysAndSortsDeterministicallyBeforeUpsert() {
            ClickBatchDedupMapper dedupMapper = mock(ClickBatchDedupMapper.class);
            ClickStatsMinuteMapper minuteMapper = mock(ClickStatsMinuteMapper.class);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            when(dedupMapper.insertIgnore(anyString(), anyInt(), anyLong())).thenReturn(1);

            ClickStatsBatchServiceImpl service = new ClickStatsBatchServiceImpl(dedupMapper, minuteMapper, registry);

            LocalDateTime m1 = LocalDateTime.of(2026, 6, 15, 10, 1, 59);
            LocalDateTime m2 = LocalDateTime.of(2026, 6, 15, 10, 2, 12);
            ClickStatsBatch batch = new ClickStatsBatch("sort-batch-001", List.of(
                    new ClickStatsBucket(2L, 10L, "weibo", m1, "MOBILE", "SAFARI", 2L),
                    new ClickStatsBucket(1L, 20L, "wechat", m2, "MOBILE", "CHROME", 3L),
                    new ClickStatsBucket(1L, 10L, "wechat", m1, "desktop", "firefox", 4L),
                    new ClickStatsBucket(1L, 10L, "wechat", m1.withSecond(5), "DESKTOP", "FIREFOX", 6L),
                    new ClickStatsBucket(1L, 10L, "douyin", m1, "MOBILE", "DOUYIN", 5L)
            ));

            BatchPersistResult result = service.persistBatch(batch);

            assertThat(result).isEqualTo(BatchPersistResult.APPLIED);
            verify(dedupMapper).insertIgnore("sort-batch-001", 4, 20L);

            ArgumentCaptor<List<ClickStatsBucket>> captor = ArgumentCaptor.forClass(List.class);
            verify(minuteMapper).batchUpsert(captor.capture());
            assertThat(captor.getValue()).containsExactly(
                    new ClickStatsBucket(1L, 10L, "douyin", LocalDateTime.of(2026, 6, 15, 10, 1, 0), "MOBILE", "DOUYIN", 5L),
                    new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 10, 1, 0), "DESKTOP", "FIREFOX", 10L),
                    new ClickStatsBucket(1L, 20L, "wechat", LocalDateTime.of(2026, 6, 15, 10, 2, 0), "MOBILE", "CHROME", 3L),
                    new ClickStatsBucket(2L, 10L, "weibo", LocalDateTime.of(2026, 6, 15, 10, 1, 0), "MOBILE", "SAFARI", 2L)
            );
        }

        @Test
        void ordersChannelsIgnoringCaseAndUsesExactSpellingOnlyAfterOtherIndexColumns() {
            ClickBatchDedupMapper dedupMapper = mock(ClickBatchDedupMapper.class);
            ClickStatsMinuteMapper minuteMapper = mock(ClickStatsMinuteMapper.class);
            when(dedupMapper.insertIgnore("mixed-case", 4, 10L)).thenReturn(1);
            ClickStatsBatchServiceImpl service = new ClickStatsBatchServiceImpl(
                    dedupMapper, minuteMapper, new SimpleMeterRegistry()
            );

            LocalDateTime minute = LocalDateTime.of(2026, 6, 15, 10, 0);
            ClickStatsBucket lower = new ClickStatsBucket(1L, 10L, "a", minute, null, null, 1L);
            ClickStatsBucket upper = new ClickStatsBucket(1L, 10L, "A", minute, null, null, 2L);
            ClickStatsBucket later = new ClickStatsBucket(1L, 10L, "A", minute.plusMinutes(1), null, null, 3L);
            ClickStatsBucket other = new ClickStatsBucket(1L, 10L, "B", minute, null, null, 4L);

            service.persistBatch(new ClickStatsBatch("mixed-case", List.of(other, later, lower, upper)));

            verify(minuteMapper).batchUpsert(List.of(upper, lower, later, other));
        }

        @Test
        @SuppressWarnings("unchecked")
        void chunksLargeBatchIntoUpsertSlicesOfMaxChunkSize() {
            ClickBatchDedupMapper dedupMapper = mock(ClickBatchDedupMapper.class);
            ClickStatsMinuteMapper minuteMapper = mock(ClickStatsMinuteMapper.class);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            when(dedupMapper.insertIgnore(anyString(), anyInt(), anyLong())).thenReturn(1);

            ClickStatsBatchServiceImpl service = new ClickStatsBatchServiceImpl(dedupMapper, minuteMapper, registry);

            LocalDateTime base = LocalDateTime.of(2026, 6, 15, 0, 0, 0);
            List<ClickStatsBucket> buckets = new ArrayList<>(1050);
            for (int i = 0; i < 1050; i++) {
                buckets.add(new ClickStatsBucket(1L, 10L, "wechat", base.plusMinutes(i), "MOBILE", "CHROME", 1L));
            }

            BatchPersistResult result = service.persistBatch(new ClickStatsBatch("chunk-unit-001", buckets));

            assertThat(result).isEqualTo(BatchPersistResult.APPLIED);
            verify(dedupMapper).insertIgnore("chunk-unit-001", 1050, 1050L);

            ArgumentCaptor<List<ClickStatsBucket>> captor = ArgumentCaptor.forClass(List.class);
            verify(minuteMapper, times(3)).batchUpsert(captor.capture());
            assertThat(captor.getAllValues()).extracting(List::size).containsExactly(500, 500, 50);
        }

        @Test
        void doesNotIncrementAppliedMetersWhenUpsertThrows() {
            ClickBatchDedupMapper dedupMapper = mock(ClickBatchDedupMapper.class);
            ClickStatsMinuteMapper minuteMapper = mock(ClickStatsMinuteMapper.class);
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            when(dedupMapper.insertIgnore(anyString(), anyInt(), anyLong())).thenReturn(1);
            when(minuteMapper.batchUpsert(anyList())).thenThrow(new DataAccessResourceFailureException("Simulated DB failure"));

            ClickStatsBatchServiceImpl service = new ClickStatsBatchServiceImpl(dedupMapper, minuteMapper, registry);
            ClickStatsBatch batch = new ClickStatsBatch("fail-unit-001", List.of(
                    new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 10, 0, 0), "MOBILE", "CHROME", 7L)
            ));

            assertThatThrownBy(() -> service.persistBatch(batch))
                    .isInstanceOf(DataAccessResourceFailureException.class);
            assertThat(registry.get(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC)
                    .tag("result", "applied").counter().count()).isZero();
            assertThat(registry.get(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC)
                    .counter().count()).isZero();
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:click_stats_batch_service_it;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password="
    })
    class TransactionalPersistenceIntegrationTests {

        @Autowired
        private CampaignMapper campaignMapper;

        @Autowired
        private TrackingLinkMapper trackingLinkMapper;

        @Autowired
        private ClickStatsBatchService clickStatsBatchService;

        @Autowired
        private ClickStatsMinuteMapper clickStatsMinuteMapper;

        @Autowired
        private MeterRegistry meterRegistry;

        @Autowired
        private JdbcTemplate jdbcTemplate;

        @AfterEach
        void tearDown() {
            jdbcTemplate.update("DELETE FROM click_stats_minute");
            jdbcTemplate.update("DELETE FROM click_batch_dedup");
            jdbcTemplate.update("DELETE FROM click_event");
            jdbcTemplate.update("DELETE FROM tracking_link");
            jdbcTemplate.update("DELETE FROM campaign");
        }

        @Test
        void persistsFreshBatchSkipsDuplicateReplayAndAccumulatesAcrossNewBatchIds() {
            long campaignId = createCampaign("批次幂等与累加活动");
            TrackingLink wechatLink = createTrackingLink(campaignId, "wechat", "BatWx001");
            TrackingLink douyinLink = createTrackingLink(campaignId, "douyin", "BatDy001");
            LocalDateTime minute = LocalDateTime.of(2026, 6, 15, 12, 30, 45);

            double appliedBefore = counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "applied");
            double duplicateBefore = counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "duplicate");
            double emptyBefore = counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "empty");
            double clicksBefore = meterRegistry.get(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC)
                    .counter().count();

            // 空批次跳过且不写去重表
            BatchPersistResult emptyResult = clickStatsBatchService.persistBatch(
                    new ClickStatsBatch("batch-empty-it", List.of())
            );
            assertThat(emptyResult).isEqualTo(BatchPersistResult.EMPTY_SKIPPED);
            assertThat(countDedupRows("batch-empty-it")).isZero();
            assertThat(counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "empty"))
                    .isEqualTo(emptyBefore + 1.0);

            // 首次写入（含批内重复键，自动合并求和后落库）
            ClickStatsBatch batch1 = new ClickStatsBatch("batch-it-001", List.of(
                    new ClickStatsBucket(campaignId, wechatLink.getId(), "wechat", minute, "mobile", "wechat", 3L),
                    new ClickStatsBucket(campaignId, wechatLink.getId(), "wechat", minute.withSecond(10), "MOBILE", "WECHAT", 2L),
                    new ClickStatsBucket(campaignId, douyinLink.getId(), "douyin", minute, null, null, 4L)
            ));
            assertThat(clickStatsBatchService.persistBatch(batch1)).isEqualTo(BatchPersistResult.APPLIED);

            Map<String, Object> dedupRow = jdbcTemplate.queryForMap(
                    "SELECT item_count, total_clicks FROM click_batch_dedup WHERE batch_id = ?",
                    "batch-it-001"
            );
            assertThat(((Number) dedupRow.get("ITEM_COUNT")).intValue()).isEqualTo(2);
            assertThat(((Number) dedupRow.get("TOTAL_CLICKS")).longValue()).isEqualTo(9L);
            assertThat(clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId)).isEqualTo(9L);
            assertThat(counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "applied"))
                    .isEqualTo(appliedBefore + 1.0);
            assertThat(meterRegistry.get(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC)
                    .counter().count()).isEqualTo(clicksBefore + 9.0);

            // 重复投递同一 batchId 必须跳过，零重复累加
            assertThat(clickStatsBatchService.persistBatch(batch1)).isEqualTo(BatchPersistResult.DUPLICATE_SKIPPED);
            assertThat(clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId)).isEqualTo(9L);
            assertThat(counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "duplicate"))
                    .isEqualTo(duplicateBefore + 1.0);
            assertThat(meterRegistry.get(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC)
                    .counter().count()).isEqualTo(clicksBefore + 9.0);

            // 新 batchId 命中同一分钟桶必须累加 click_count
            ClickStatsBatch batch2 = new ClickStatsBatch("batch-it-002", List.of(
                    new ClickStatsBucket(campaignId, wechatLink.getId(), "wechat", minute, "MOBILE", "WECHAT", 7L)
            ));
            assertThat(clickStatsBatchService.persistBatch(batch2)).isEqualTo(BatchPersistResult.APPLIED);
            assertThat(clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId)).isEqualTo(16L);

            Long wechatBucketClicks = jdbcTemplate.queryForObject(
                    "SELECT click_count FROM click_stats_minute WHERE campaign_id = ? AND tracking_link_id = ? AND stat_minute = ?",
                    Long.class,
                    campaignId, wechatLink.getId(), LocalDateTime.of(2026, 6, 15, 12, 30, 0)
            );
            assertThat(wechatBucketClicks).isEqualTo(12L);
            assertThat(counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "applied"))
                    .isEqualTo(appliedBefore + 2.0);
            assertThat(meterRegistry.get(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC)
                    .counter().count()).isEqualTo(clicksBefore + 16.0);
        }

        @Test
        void persistsLargeBatchAcrossMultipleChunksAccurately() {
            long campaignId = createCampaign("大分块批量入库活动");
            TrackingLink link = createTrackingLink(campaignId, "wechat", "BatLg001");
            LocalDateTime start = LocalDateTime.of(2026, 6, 1, 0, 0, 0);

            int totalBuckets = ClickStatsBatchServiceImpl.UPSERT_CHUNK_SIZE * 2 + 25;
            List<ClickStatsBucket> buckets = new ArrayList<>(totalBuckets);
            for (int i = 0; i < totalBuckets; i++) {
                buckets.add(new ClickStatsBucket(
                        campaignId,
                        link.getId(),
                        "wechat",
                        start.plusMinutes(i),
                        "MOBILE",
                        "CHROME",
                        2L
                ));
            }

            BatchPersistResult result = clickStatsBatchService.persistBatch(
                    new ClickStatsBatch("batch-large-chunk-it", buckets)
            );

            assertThat(result).isEqualTo(BatchPersistResult.APPLIED);
            Integer rowCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM click_stats_minute WHERE campaign_id = ?",
                    Integer.class,
                    campaignId
            );
            assertThat(rowCount).isEqualTo(totalBuckets);
            assertThat(clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId))
                    .isEqualTo(totalBuckets * 2L);
        }

        @Test
        void rollsBackDedupAndEarlierChunksWhenUpsertFailsSoRetryWithSameBatchIdSucceeds() {
            long campaignId = createCampaign("事务回滚与重试恢复活动");
            TrackingLink validLink = createTrackingLink(campaignId, "wechat", "BatRb001");
            LocalDateTime start = LocalDateTime.of(2026, 6, 15, 0, 0, 0);

            // 构造跨两个分块的批次：第 1 个分块 500 条合法桶，第 2 个分块含非法外键触发真实数据库异常
            List<ClickStatsBucket> failingBuckets = new ArrayList<>(ClickStatsBatchServiceImpl.UPSERT_CHUNK_SIZE + 1);
            for (int i = 0; i < ClickStatsBatchServiceImpl.UPSERT_CHUNK_SIZE; i++) {
                failingBuckets.add(new ClickStatsBucket(
                        campaignId,
                        validLink.getId(),
                        "wechat",
                        start.plusMinutes(i),
                        "MOBILE",
                        "CHROME",
                        1L
                ));
            }
            failingBuckets.add(new ClickStatsBucket(
                    campaignId,
                    999_999L,
                    "wechat",
                    start.plusMinutes(ClickStatsBatchServiceImpl.UPSERT_CHUNK_SIZE),
                    "MOBILE",
                    "CHROME",
                    1L
            ));

            String retryBatchId = "batch-rollback-retry-001";
            double appliedBefore = counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "applied");
            double clicksBefore = meterRegistry.get(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC)
                    .counter().count();

            assertThatThrownBy(() -> clickStatsBatchService.persistBatch(new ClickStatsBatch(retryBatchId, failingBuckets)))
                    .isInstanceOf(DataIntegrityViolationException.class);

            // 验证去重表与首个分块的聚合表记录全部回滚，指标未错误递增
            assertThat(countDedupRows(retryBatchId)).isZero();
            assertThat(clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId)).isZero();
            assertThat(counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "applied"))
                    .isEqualTo(appliedBefore);
            assertThat(meterRegistry.get(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC)
                    .counter().count()).isEqualTo(clicksBefore);

            // 使用相同的 batchId 携带合法数据重试，必须成功落库并返回 APPLIED
            ClickStatsBatch retryBatch = new ClickStatsBatch(retryBatchId, List.of(
                    new ClickStatsBucket(campaignId, validLink.getId(), "wechat", start, "MOBILE", "CHROME", 11L)
            ));
            assertThat(clickStatsBatchService.persistBatch(retryBatch)).isEqualTo(BatchPersistResult.APPLIED);
            assertThat(countDedupRows(retryBatchId)).isEqualTo(1);
            assertThat(clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId)).isEqualTo(11L);
            assertThat(counterValue(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC, "applied"))
                    .isEqualTo(appliedBefore + 1.0);
            assertThat(meterRegistry.get(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC)
                    .counter().count()).isEqualTo(clicksBefore + 11.0);
        }

        private double counterValue(String metricName, String resultTag) {
            return meterRegistry.get(metricName).tag("result", resultTag).counter().count();
        }

        private int countDedupRows(String batchId) {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM click_batch_dedup WHERE batch_id = ?",
                    Integer.class,
                    batchId
            );
            return count == null ? 0 : count;
        }

        private long createCampaign(String name) {
            Campaign campaign = new Campaign();
            campaign.setName(name);
            campaignMapper.insert(campaign);
            return campaign.getId();
        }

        private TrackingLink createTrackingLink(long campaignId, String channel, String shortCode) {
            TrackingLink link = new TrackingLink();
            link.setCampaignId(campaignId);
            link.setChannel(channel);
            link.setShortCode(shortCode);
            link.setTargetUrl("https://example.com/" + channel + "/" + shortCode);
            link.setStatus("ACTIVE");
            trackingLinkMapper.insert(link);
            return link;
        }
    }
}
