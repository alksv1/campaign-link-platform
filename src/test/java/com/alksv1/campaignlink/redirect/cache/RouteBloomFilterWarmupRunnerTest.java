package com.alksv1.campaignlink.redirect.cache;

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
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doThrow;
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
        new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, disabled)
                .run(new DefaultApplicationArguments());

        BloomFilterProperties noWarmup = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 2);
        new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, noWarmup)
                .run(new DefaultApplicationArguments());

        verifyNoInteractions(trackingLinkMapper, routeBloomFilter);
    }

    @Test
    void warmsUpMultipleKeysetPagesAndMarksFilterReady() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 2);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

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
        order.verify(trackingLinkMapper).selectShortCodePageAfterId(0L, 2);
        order.verify(routeBloomFilter).addAll(List.of("Warm0001", "Warm0002"));
        order.verify(trackingLinkMapper).selectShortCodePageAfterId(2L, 2);
        order.verify(routeBloomFilter).addAll(List.of("Warm0003", "Warm0004"));
        order.verify(trackingLinkMapper).selectShortCodePageAfterId(9L, 2);
        order.verify(routeBloomFilter).addAll(List.of("Warm0005"));
        order.verify(routeBloomFilter).markReady();
        verify(routeBloomFilter, never()).checkConnectivity();
    }

    @Test
    void marksReadyOnEmptyDatabaseWhenRedisIsReachable() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 1000)).thenReturn(List.of());
        when(routeBloomFilter.checkConnectivity()).thenReturn(true);
        when(routeBloomFilter.markReady()).thenReturn(true);

        runner.run(new DefaultApplicationArguments());

        verify(routeBloomFilter).checkConnectivity();
        verify(routeBloomFilter).markReady();
        verify(routeBloomFilter, never()).addAll(anyCollection());
    }

    @Test
    void keepsNotReadyOnEmptyDatabaseWhenRedisIsUnreachable() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 1000)).thenReturn(List.of());
        when(routeBloomFilter.checkConnectivity()).thenReturn(false);

        runner.run(new DefaultApplicationArguments());

        verify(routeBloomFilter).checkConnectivity();
        verify(routeBloomFilter, never()).markReady();
    }

    @Test
    void abortsWarmupAndKeepsNotReadyWhenRedisWriteFailsMidPagination() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 2);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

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

        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 1000))
                .thenThrow(new DataAccessResourceFailureException("Simulated MySQL unavailable"));

        assertThatCode(() -> runner.run(new DefaultApplicationArguments())).doesNotThrowAnyException();

        verify(routeBloomFilter, never()).markReady();
    }

    @Test
    void handlesMarkReadyFailureGracefullyAfterLoadingPages() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 2);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(trackingLinkMapper, routeBloomFilter, props);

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
                meterRegistry
        );
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.hasKey("cl:bloom:route")).thenReturn(Boolean.FALSE);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(trackingLinkMapper.selectShortCodePageAfterId(0L, 1000)).thenReturn(List.of());

        // 场景 1：空库预热成功写入哨兵键，过滤器进入 ready=true
        RouteBloomFilter healthyFilter = new RouteBloomFilter(redisTemplate, props, breaker, meterRegistry);
        new RouteBloomFilterWarmupRunner(trackingLinkMapper, healthyFilter, props)
                .run(new DefaultApplicationArguments());

        verify(valueOps).set("cl:bloom:route:ready", "1");
        assertThat(healthyFilter.isReady()).isTrue();

        // 场景 2：空库连通性校验通过但写入哨兵键失败，预热不抛异常且过滤器保持 ready=false（fail-open）
        doThrow(new RedisConnectionFailureException("Simulated sentinel write failure"))
                .when(valueOps).set("cl:bloom:route:ready", "1");
        RouteBloomFilter failedSentinelFilter = new RouteBloomFilter(redisTemplate, props, breaker, meterRegistry);
        assertThatCode(() -> new RouteBloomFilterWarmupRunner(trackingLinkMapper, failedSentinelFilter, props)
                .run(new DefaultApplicationArguments())).doesNotThrowAnyException();

        assertThat(failedSentinelFilter.isReady()).isFalse();
    }

    private static TrackingLink link(long id, String shortCode) {
        TrackingLink link = new TrackingLink();
        link.setId(id);
        link.setShortCode(shortCode);
        return link;
    }
}
