package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.event.ShortLinkCreatedEvent;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteBloomFilterAndWarmupTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ShortLinkMapper shortLinkMapper;

    private SimpleMeterRegistry registry;
    private RedisCircuitBreaker circuitBreaker;
    private BloomFilterProperties properties;
    private RouteBloomFilter bloomFilter;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        circuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                registry,
                Clock.fixed(Instant.parse("2026-06-15T10:00:00Z"), ZoneOffset.UTC)
        );
        properties = new BloomFilterProperties(true, "sl:bloom:test", 1000, 0.01, true, 2, 30_000L);
        bloomFilter = new RouteBloomFilter(redisTemplate, properties, circuitBreaker, registry);
    }

    @Test
    void checksAddsAndFailsOpenWhenNotReadyOrRedisFails() {
        // Starts not ready because warmupOnStartup=true -> fail-open
        assertThat(bloomFilter.isReady()).isFalse();
        assertThat(bloomFilter.mightContain("AbCd1234")).isTrue();
        assertThat(bloomFilter.mightContain("  ")).isTrue();

        // Warmup -> ready
        when(redisTemplate.execute(eq(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), anyList(), any(), any())).thenReturn("tok-1");
        when(redisTemplate.execute(eq(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("tok-1"))).thenReturn(1L);
        assertThat(bloomFilter.beginWarmup()).isTrue();
        assertThat(bloomFilter.markReady()).isTrue();
        assertThat(bloomFilter.isReady()).isTrue();

        // Rejected (0), passed (1), unexpected (9), sentinel missing (-1)
        when(redisTemplate.execute(eq(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenReturn(0L, 1L, 9L, -1L);
        assertThat(bloomFilter.mightContain("AbCd1234")).isFalse();
        assertThat(bloomFilter.mightContain("AbCd1234")).isTrue();
        assertThat(bloomFilter.mightContain("AbCd1234")).isTrue();
        assertThat(bloomFilter.mightContain("AbCd1234")).isTrue();
        assertThat(bloomFilter.isReady()).isFalse();

        // Add success and add error -> marks dirty & invalidates shared readiness
        when(redisTemplate.execute(eq(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenReturn(1L)
                .thenThrow(new RedisConnectionFailureException("redis down"));
        assertThat(bloomFilter.add("AbCd1234")).isTrue();
        assertThat(bloomFilter.add("Fail0001")).isFalse();
        assertThat(bloomFilter.isDirty()).isTrue();
        verify(redisTemplate).delete(List.of("sl:bloom:test:ready", "sl:bloom:test:generation"));

        // Event listener isolates runtime errors
        RouteBloomFilter mockBloom = mock(RouteBloomFilter.class);
        doThrow(new RuntimeException("boom")).when(mockBloom).add("ErrCode1");
        RouteBloomFilterEventListener listener = new RouteBloomFilterEventListener(mockBloom);
        listener.onShortLinkCreated(new ShortLinkCreatedEvent(1L, "ErrCode1"));
        listener.onShortLinkCreated(null);
        verify(mockBloom).add("ErrCode1");
    }

    @Test
    void warmsUpAcrossCursorPagesAndRecoversWhenNotReady() {
        ShortLink l1 = link(1L, "Warm0001");
        ShortLink l2 = link(2L, "Warm0002");
        ShortLink l3 = link(3L, "Warm0003");
        when(shortLinkMapper.selectShortCodePageAfterId(0L, 2)).thenReturn(List.of(l1, l2));
        when(shortLinkMapper.selectShortCodePageAfterId(2L, 2)).thenReturn(List.of(l3));

        when(redisTemplate.execute(eq(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), anyList(), any(), any())).thenReturn("tok-w");
        when(redisTemplate.execute(eq(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class))).thenReturn(1L);
        when(redisTemplate.execute(eq(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("tok-w"))).thenReturn(1L);

        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(shortLinkMapper, bloomFilter, properties);
        try {
            runner.run(new DefaultApplicationArguments());
            assertThat(bloomFilter.isReady()).isTrue();

            // Already ready & clean -> recover() is no-op
            runner.recover();

            // Degrade to not ready -> recover() re-warms
            bloomFilter.markNotReady();
            runner.recover();
            assertThat(bloomFilter.isReady()).isTrue();
        } finally {
            runner.stopRecovery();
        }
    }

    @Test
    void coversBloomDisabledCircuitOpenBatchFailuresAndWarmupEdgePaths() {
        // Disabled bloom filter
        RouteBloomFilter disabled = new RouteBloomFilter(
                redisTemplate,
                new BloomFilterProperties(false, "sl:bloom:off", 1000, 0.01, false, 10, 30_000L),
                circuitBreaker,
                registry
        );
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.readySentinelKey()).isEqualTo("sl:bloom:off:ready");
        assertThat(disabled.mightContain("AbCd1234")).isTrue();
        assertThat(disabled.add("AbCd1234")).isTrue();
        assertThat(disabled.addAll(List.of("AbCd1234"))).isTrue();
        assertThat(disabled.beginWarmup()).isFalse();

        // markReady without warmup token returns false
        assertThat(bloomFilter.markReady()).isFalse();

        // mightContain Redis error degrades cleanly & fails open
        when(redisTemplate.execute(eq(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), anyList(), any(), any())).thenReturn("tok-e");
        when(redisTemplate.execute(eq(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("tok-e"))).thenReturn(1L);
        assertThat(bloomFilter.beginWarmup()).isTrue();
        assertThat(bloomFilter.markReady()).isTrue();
        when(redisTemplate.execute(eq(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("err"));
        assertThat(bloomFilter.mightContain("AbCd1234")).isTrue();

        // ADD_BITS returning -1 marks notReady; returning 0 throws and marks dirty
        when(redisTemplate.execute(eq(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenReturn(-1L, 0L);
        assertThat(bloomFilter.add("MissBit1")).isTrue();
        assertThat(bloomFilter.isReady()).isFalse();
        assertThat(bloomFilter.add("BadConf1")).isFalse();
        assertThat(bloomFilter.isDirty()).isTrue();

        // addAll failure path
        when(redisTemplate.execute(eq(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("batch fail"));
        assertThat(bloomFilter.addAll(List.of("Batch001", "Batch002"))).isFalse();

        // Circuit breaker open short-circuits mightContain, add, addAll, beginWarmup, markReady
        RedisCircuitBreaker openCb = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(60), 1),
                registry,
                Clock.fixed(Instant.parse("2026-06-15T10:00:00Z"), ZoneOffset.UTC)
        );
        openCb.tryAcquirePermission();
        openCb.onFailure();
        RouteBloomFilter cbBloom = new RouteBloomFilter(
                redisTemplate,
                new BloomFilterProperties(true, "sl:bloom:cb", 1000, 0.01, false, 10, 30_000L),
                openCb,
                registry
        );
        assertThat(cbBloom.mightContain("AbCd1234")).isTrue();
        assertThat(cbBloom.add("AbCd1234")).isFalse();
        assertThat(cbBloom.addAll(List.of("AbCd1234"))).isFalse();
        assertThat(cbBloom.beginWarmup()).isFalse();

        // Warmup runner error & empty-DB paths
        RouteBloomFilter mockBloom = mock(RouteBloomFilter.class);
        RouteBloomFilterWarmupRunner runner = new RouteBloomFilterWarmupRunner(shortLinkMapper, mockBloom, properties);
        try {
            when(mockBloom.beginWarmup()).thenReturn(false);
            runner.run(new DefaultApplicationArguments());

            when(mockBloom.beginWarmup()).thenReturn(true);
            when(shortLinkMapper.selectShortCodePageAfterId(0L, 2)).thenReturn(List.of());
            when(mockBloom.markReady()).thenReturn(false);
            runner.run(new DefaultApplicationArguments());

            when(shortLinkMapper.selectShortCodePageAfterId(0L, 2)).thenReturn(List.of(link(1L, "FailW001")));
            when(mockBloom.addAll(anyList())).thenReturn(false);
            runner.run(new DefaultApplicationArguments());

            when(shortLinkMapper.selectShortCodePageAfterId(0L, 2)).thenThrow(new RuntimeException("db down"));
            runner.run(new DefaultApplicationArguments());
        } finally {
            runner.stopRecovery();
        }
    }

    private static ShortLink link(long id, String shortCode) {
        ShortLink link = new ShortLink();
        link.setId(id);
        link.setShortCode(shortCode);
        return link;
    }
}
