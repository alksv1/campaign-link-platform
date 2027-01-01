package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.redirect.RedirectServiceTestSupport;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteBloomFilterWarmupRunnerTest {

    @Mock
    private TrackingLinkMapper trackingLinkMapper;

    @Mock
    private RouteBloomFilter routeBloomFilter;

    @Test
    void skipsWarmupWhenDisabledOrWarmupOnStartupIsFalse() {
        BloomFilterProperties disabled = new BloomFilterProperties(false, "cl:bloom:route", 1_000_000L, 0.01, true, 2);
        RouteBloomFilterWarmupRunner disabledRunner = new RouteBloomFilterWarmupRunner(
                trackingLinkMapper, routeBloomFilter, disabled);
        disabledRunner.run(new DefaultApplicationArguments());
        disabledRunner.recover();

        BloomFilterProperties noWarmup = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 2);
        new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, noWarmup)
                .run(new DefaultApplicationArguments());

        verifyNoInteractions(trackingLinkMapper, routeBloomFilter);
    }

    @Test
    void warmsUpMultipleKeysetPagesAndMarksFilterReady() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 2);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

        when(routeBloomFilter.beginWarmup()).thenReturn(true);
        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 2))
                .thenReturn(List.of(link(1L, "Warm0001"), link(2L, "Warm0002")));
        when(trackingLinkMapper.selectShortCodePageAfterId(2L, 2))
                .thenReturn(List.of(link(5L, "Warm0003"), link(9L, "Warm0004")));
        when(trackingLinkMapper.selectShortCodePageAfterId(9L, 2))
                .thenReturn(List.of(link(12L, "Warm0005")));
        when(routeBloomFilter.addAll(anyCollection())).thenReturn(true);
        when(routeBloomFilter.markReady()).thenReturn(true);

        runner.run(new DefaultApplicationArguments());

        InOrder order = inOrder(trackingLinkMapper, routeBloomFilter);
        order.verify(routeBloomFilter).beginWarmup();
        order.verify(trackingLinkMapper).selectShortCodePageAfterId(0L, 2);
        order.verify(routeBloomFilter).addAll(List.of("Warm0001", "Warm0002"));
        order.verify(trackingLinkMapper).selectShortCodePageAfterId(2L, 2);
        order.verify(routeBloomFilter).addAll(List.of("Warm0003", "Warm0004"));
        order.verify(trackingLinkMapper).selectShortCodePageAfterId(9L, 2);
        order.verify(routeBloomFilter).addAll(List.of("Warm0005"));
        order.verify(routeBloomFilter).markReady();
    }

    @Test
    void marksReadyOnEmptyDatabaseWhenRedisIsReachable() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 1000)).thenReturn(List.of());
        when(routeBloomFilter.beginWarmup()).thenReturn(true);
        when(routeBloomFilter.markReady()).thenReturn(true);

        runner.run(new DefaultApplicationArguments());

        verify(routeBloomFilter).beginWarmup();
        verify(routeBloomFilter).markReady();
        verify(routeBloomFilter, never()).addAll(anyCollection());
    }

    @Test
    void keepsNotReadyOnEmptyDatabaseWhenRedisIsUnreachable() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

        when(routeBloomFilter.beginWarmup()).thenReturn(false);

        runner.run(new DefaultApplicationArguments());

        verify(routeBloomFilter).beginWarmup();
        verifyNoInteractions(trackingLinkMapper);
        verify(routeBloomFilter, never()).markReady();
    }

    @Test
    void abortsWarmupAndKeepsNotReadyWhenRedisWriteFailsMidPagination() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 2);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

        when(routeBloomFilter.beginWarmup()).thenReturn(true);
        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 2))
                .thenReturn(List.of(link(1L, "Warm0001"), link(2L, "Warm0002")));
        when(routeBloomFilter.addAll(List.of("Warm0001", "Warm0002"))).thenReturn(false);

        assertThatCode(() -> runner.run(new DefaultApplicationArguments())).doesNotThrowAnyException();

        verify(trackingLinkMapper, never()).selectShortCodePageAfterId(2L, 2);
        verify(routeBloomFilter, never()).markReady();
    }

    @Test
    void swallowsDatabaseExceptionDuringWarmupAndKeepsNotReady() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

        when(routeBloomFilter.beginWarmup()).thenReturn(true);
        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 1000))
                .thenThrow(new DataAccessResourceFailureException("Simulated MySQL unavailable"));

        assertThatCode(() -> runner.run(new DefaultApplicationArguments())).doesNotThrowAnyException();

        verify(routeBloomFilter, never()).markReady();
    }

    @Test
    void handlesMarkReadyFailureGracefullyAfterLoadingPages() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 2);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

        when(routeBloomFilter.beginWarmup()).thenReturn(true);
        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 2))
                .thenReturn(List.of(link(1L, "Warm0001")));
        when(routeBloomFilter.addAll(List.of("Warm0001"))).thenReturn(true);
        when(routeBloomFilter.markReady()).thenReturn(false);

        assertThatCode(() -> runner.run(new DefaultApplicationArguments())).doesNotThrowAnyException();

        verify(routeBloomFilter).markReady();
        verify(routeBloomFilter, never()).bitSize();
    }

    @Test
    @SuppressWarnings("unchecked")
    void writesReadySentinelOnEmptyDatabaseAndKeepsNotReadyWhenSentinelWriteFails() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        );
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(same(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), anyList(), eq("clean"), any(String.class)))
                .thenReturn("token");
        when(redisTemplate.execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("token")))
                .thenReturn(1L)
                .thenThrow(new RedisConnectionFailureException("Simulated sentinel write failure"));
        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 1000)).thenReturn(List.of());

        // 场景 1：空库预热成功写入哨兵键，过滤器进入 ready=true
        RouteBloomFilter healthyFilter = new RouteBloomFilter(redisTemplate, props, breaker, meterRegistry);
        new RouteBloomFilterWarmupRunner(trackingLinkMapper, healthyFilter, props)
                .run(new DefaultApplicationArguments());

        assertThat(RouteBloomFilter.BEGIN_WARMUP_SCRIPT.getScriptAsString()).contains("redis.call('SET', KEYS[1], '', 'NX')");
        assertThat(RouteBloomFilter.MARK_READY_SCRIPT.getScriptAsString())
                .containsSubsequence("redis.call('GET', KEYS[3]) ~= ARGV[1]", "return 0", "redis.call('SET', KEYS[2], '1')");
        when(redisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenReturn(0L);
        assertThat(healthyFilter.mightContain("Absent01")).isFalse();
        assertThat(healthyFilter.isReady()).isTrue();

        // 场景 2：空库连通性校验通过但写入哨兵键失败，预热不抛异常且过滤器保持 ready=false（fail-open）
        RouteBloomFilter failedSentinelFilter = new RouteBloomFilter(redisTemplate, props, breaker, meterRegistry);
        assertThatCode(() -> new RouteBloomFilterWarmupRunner(trackingLinkMapper, failedSentinelFilter, props)
                .run(new DefaultApplicationArguments())).doesNotThrowAnyException();

        assertThat(failedSentinelFilter.isReady()).isFalse();
    }

    @Test
    void backgroundTaskRetriesFailedStartupScan() throws InterruptedException {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.01, true, 2, 20);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);
        when(routeBloomFilter.beginWarmup()).thenReturn(true);
        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 2))
                .thenThrow(new DataAccessResourceFailureException("DB unavailable at startup"))
                .thenReturn(List.of());
        CountDownLatch published = new CountDownLatch(1);
        when(routeBloomFilter.markReady()).thenAnswer(invocation -> {
            published.countDown();
            return true;
        });

        runner.run(new DefaultApplicationArguments());
        verify(routeBloomFilter, never()).markReady();
        try {
            runner.startRecovery();
            assertThat(published.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            runner.stopRecovery();
        }
    }

    @Test
    void recoversMissedWriteAfterOpenCircuitAndSkipsHealthyTicks() {
        RedirectServiceTestSupport.MutableClock clock =
                RedirectServiceTestSupport.mutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1), registry, clock);
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.01, false, 2);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RouteBloomFilter filter = new RouteBloomFilter(redis, props, breaker, registry);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, filter, props);

        breaker.tryAcquirePermission();
        breaker.onFailure();
        assertThat(filter.add("Lost0001")).isFalse();
        runner.recover();
        verifyNoInteractions(trackingLinkMapper, redis);
        assertThat(filter.isDirty()).isTrue();

        clock.advance(Duration.ofSeconds(10).plusMillis(1));
        when(redis.execute(same(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), anyList(), eq("dirty"), any(String.class)))
                .thenReturn("generation");
        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 2))
                .thenReturn(List.of(link(1, "Old00001"), link(2, "Old00002")));
        when(trackingLinkMapper.selectShortCodePageAfterId(2L, 2)).thenReturn(List.of(link(9, "Lost0001")));
        when(redis.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class))).thenReturn(1L);
        when(redis.execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("generation"))).thenReturn(1L);

        runner.recover();

        InOrder order = inOrder(redis, trackingLinkMapper);
        order.verify(redis).execute(same(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), anyList(), eq("dirty"), any(String.class));
        order.verify(trackingLinkMapper).selectShortCodePageAfterId(0L, 2);
        order.verify(redis).execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class));
        order.verify(trackingLinkMapper).selectShortCodePageAfterId(2L, 2);
        order.verify(redis).execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class));
        order.verify(redis).execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("generation"));
        assertThat(filter.isReady()).isTrue();
        assertThat(filter.isDirty()).isFalse();
        clearInvocations(redis, trackingLinkMapper);
        runner.recover();
        verifyNoInteractions(redis, trackingLinkMapper);
    }

    @Test
    void recoversAfterBitmapLossAndRetriesWhenAnotherInstanceInvalidatesTheScan() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                registry,
                Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        );
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.01, false, 2);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RouteBloomFilter filter = new RouteBloomFilter(redis, props, breaker, registry);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, filter, props);

        when(redis.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenReturn(-1L, 1L);
        assertThat(filter.mightContain("Present1")).isTrue();
        assertThat(filter.isReady()).isFalse();
        when(redis.execute(same(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), anyList(), eq("clean"), any(String.class)))
                .thenReturn("before", "after");
        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 2)).thenReturn(List.of(link(1, "Present1")));
        when(redis.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class))).thenReturn(1L);
        when(redis.execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("before"))).thenReturn(0L);
        when(redis.execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("after"))).thenReturn(1L);

        runner.recover();
        assertThat(filter.isReady()).isFalse();
        runner.recover();
        assertThat(filter.isReady()).isTrue();
        assertThat(filter.mightContain("Present1")).isTrue();
    }

    private static TrackingLink link(long id, String shortCode) {
        TrackingLink link = new TrackingLink();
        link.setId(id);
        link.setShortCode(shortCode);
        return link;
    }
}
