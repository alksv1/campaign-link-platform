package com.alksv1.campaignlink.shortlink.click;

import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import com.alksv1.campaignlink.common.event.ClickStatsBucketItem;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class AsyncAggregatingClickPublisherTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-06-15T04:12:47Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);

    @Test
    void aggregatesByScopeAndDimensionsIntoGroupedBatchMessagesWithUniqueBatchIds() {
        List<ClickStatsBatchMessage> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ClickEventsProperties props = new ClickEventsProperties(
                ClickEventsProperties.Mode.ROCKETMQ, 1024, Duration.ofSeconds(30), 1000, 500, Duration.ofSeconds(2)
        );
        ClickEventsDegradationController controller = new ClickEventsDegradationController(
                ClickEventsDegradationProperties.defaults(), registry, FIXED_CLOCK
        );

        try (AsyncAggregatingClickPublisher publisher = new AsyncAggregatingClickPublisher(
                props, dispatched::add, controller, registry, FIXED_CLOCK
        )) {
            publisher.start();
            String iosWechat = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 MicroMessenger/8.0.49";
            LocalDateTime s10 = LocalDateTime.of(2026, 6, 15, 4, 12, 10);
            LocalDateTime s55 = LocalDateTime.of(2026, 6, 15, 4, 12, 55);

            // 3 clicks in (default, MARKETING) -> aggregated into 1 bucket item
            publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "AbCd1234", iosWechat, s10));
            publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "AbCd1234", iosWechat, s55));
            publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "AbCd1234", iosWechat, null));
            // 1 click in (default, SYSTEM) -> separate batch message with bizType=SYSTEM
            publisher.recordClick(new ClickEventCommand("default", "SYSTEM", "sys-9", "SysC0001", "curl/8.7.1", s10));

            publisher.flushNow();
        }

        assertThat(dispatched).hasSize(2);
        assertThat(dispatched.get(0).batchId()).isNotEqualTo(dispatched.get(1).batchId());
        ClickStatsBatchMessage marketing = dispatched.stream().filter(m -> "MARKETING".equals(m.bizType())).findFirst().orElseThrow();
        ClickStatsBatchMessage system = dispatched.stream().filter(m -> "SYSTEM".equals(m.bizType())).findFirst().orElseThrow();

        assertThat(marketing.appId()).isEqualTo("default");
        assertThat(marketing.emittedAt()).isEqualTo(FIXED_INSTANT);
        assertThat(marketing.items()).containsExactly(
                new ClickStatsBucketItem("AbCd1234", "camp-1", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "MOBILE", "WECHAT", 3L)
        );
        assertThat(system.items()).containsExactly(
                new ClickStatsBucketItem("SysC0001", "sys-9", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "BOT", "CURL", 1L)
        );
        assertThat(counter(registry, AsyncAggregatingClickPublisher.EVENTS_METRIC, "enqueued")).isEqualTo(4.0);
        assertThat(counter(registry, AsyncAggregatingClickPublisher.FLUSHES_METRIC, "success")).isEqualTo(2.0);
    }

    @Test
    void closeFlushesThePartialBatchWithoutMergingAdjacentMinutes() {
        List<ClickStatsBatchMessage> dispatched = new CopyOnWriteArrayList<>();
        var registry = new SimpleMeterRegistry();
        var props = new ClickEventsProperties(
                ClickEventsProperties.Mode.ROCKETMQ, 64, Duration.ofMinutes(1), 100, 50, Duration.ofSeconds(5)
        );
        var controller = new ClickEventsDegradationController(
                ClickEventsDegradationProperties.defaults(), registry, FIXED_CLOCK
        );
        LocalDateTime minute = LocalDateTime.of(2026, 6, 15, 4, 12);
        try (var publisher = new AsyncAggregatingClickPublisher(
                props, dispatched::add, controller, registry, FIXED_CLOCK
        )) {
            publisher.start();
            var first = new ClickEventCommand("default", "MARKETING", "camp-1", "Tail0001",
                    "curl/8.7.1", minute.plusSeconds(59));
            publisher.recordClick(first);
            publisher.recordClick(first);
            publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Tail0001",
                    "curl/8.7.1", minute.plusMinutes(1)));
        }

        assertThat(dispatched).singleElement().satisfies(batch ->
                assertThat(batch.items()).containsExactlyInAnyOrder(
                        new ClickStatsBucketItem("Tail0001", "camp-1", minute, "BOT", "CURL", 2),
                        new ClickStatsBucketItem("Tail0001", "camp-1", minute.plusMinutes(1), "BOT", "CURL", 1)
                ));
    }

    @Test
    void entersSheddingOnRepeatedFailuresAndRecoversAfterCooldown() {
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        List<ClickStatsBatchMessage> succeeded = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ClickEventsProperties props = new ClickEventsProperties(
                ClickEventsProperties.Mode.ROCKETMQ, 64, Duration.ofSeconds(30), 1000, 500, Duration.ofSeconds(2)
        );
        ClickEventsDegradationController controller = new ClickEventsDegradationController(
                ClickEventsDegradationProperties.defaults(), registry, clock
        );

        AtomicBoolean failing = new AtomicBoolean(true);
        ClickStatsBatchDispatcher dispatcher = message -> {
            if (failing.get()) {
                throw new RuntimeException("broker down");
            }
            succeeded.add(message);
        };

        try (AsyncAggregatingClickPublisher publisher = new AsyncAggregatingClickPublisher(
                props, dispatcher, controller, registry, clock
        )) {
            publisher.start();

            for (int i = 0; i < 3; i++) {
                publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Fail0001", "curl/8.7.1"));
                publisher.flushNow();
            }
            assertThat(controller.currentLevel()).isEqualTo(ClickEventsDegradationLevel.SHEDDING);

            for (int i = 0; i < 4; i++) {
                publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Shed0001", "curl/8.7.1"));
            }
            assertThat(counter(registry, AsyncAggregatingClickPublisher.EVENTS_METRIC, "dropped_degraded")).isEqualTo(4.0);

            failing.set(false);
            clock.advance(Duration.ofSeconds(15));
            publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Prob0001", "curl/8.7.1"));
            publisher.flushNow();

            assertThat(controller.currentLevel()).isEqualTo(ClickEventsDegradationLevel.NORMAL);
            assertThat(controller.consecutiveFailures()).isZero();
            assertThat(succeeded).hasSize(1);
        }
    }

    @Test
    void dropsOverflowWhenQueueFullDrainsOnGracefulStopAndHandlesMalformedAndManualOverride() throws Exception {
        CountDownLatch dispatcherEntered = new CountDownLatch(1);
        CountDownLatch releaseDispatcher = new CountDownLatch(1);
        List<ClickStatsBatchMessage> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ClickEventsProperties props = new ClickEventsProperties(
                ClickEventsProperties.Mode.ROCKETMQ, 2, Duration.ofSeconds(60), 1, 500, Duration.ofSeconds(3)
        );
        ClickEventsDegradationController disabledDegradation = new ClickEventsDegradationController(
                new ClickEventsDegradationProperties(false, null, 0.85, 0.50, 3, Duration.ofSeconds(15), Duration.ofSeconds(5)),
                registry,
                FIXED_CLOCK
        );

        ClickStatsBatchDispatcher blockingDispatcher = message -> {
            dispatched.add(message);
            if (dispatched.size() == 1) {
                dispatcherEntered.countDown();
                try {
                    releaseDispatcher.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        AsyncAggregatingClickPublisher publisher = new AsyncAggregatingClickPublisher(
                props, blockingDispatcher, disabledDegradation, registry, FIXED_CLOCK
        );
        publisher.start();

        // Malformed commands ignored
        publisher.recordClick(null);
        publisher.recordClick(new ClickEventCommand(" ", "MARKETING", "camp-1", "AbCd1234", null));
        assertThat(counter(registry, AsyncAggregatingClickPublisher.EVENTS_METRIC, "dropped_malformed")).isEqualTo(2.0);

        // Fill queue while worker blocked -> overflow dropped without blocking
        publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Sat00001", null));
        assertThat(dispatcherEntered.await(2, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 4; i++) {
            publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Sat00001", null));
        }
        assertThat(publisher.queueSize()).isEqualTo(2);
        assertThat(counter(registry, AsyncAggregatingClickPublisher.EVENTS_METRIC, "dropped_queue_full")).isEqualTo(2.0);

        // Manual override -> SHEDDING -> clearManualOverride
        disabledDegradation.setManualOverride(ClickEventsDegradationLevel.SHEDDING);
        publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Man00001", null));
        assertThat(counter(registry, AsyncAggregatingClickPublisher.EVENTS_METRIC, "dropped_degraded")).isEqualTo(1.0);
        disabledDegradation.clearManualOverride();

        // Graceful shutdown drains remaining 2 queued events
        releaseDispatcher.countDown();
        publisher.stop();
        assertThat(publisher.isRunning()).isFalse();
        assertThat(publisher.queueSize()).isZero();
        long totalClicks = dispatched.stream()
                .flatMap(m -> m.items().stream())
                .mapToLong(ClickStatsBucketItem::clickCount)
                .sum();
        assertThat(totalClicks).isEqualTo(3L);

        // Post-shutdown click dropped
        publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Aft00001", null));
        assertThat(counter(registry, AsyncAggregatingClickPublisher.EVENTS_METRIC, "dropped_shutdown")).isEqualTo(1.0);

        // NoOp & Converter checks
        new NoOpClickStatsEventPublisher().recordClick(new ClickEventCommand("default", "MARKETING", "c1", "AbCd1234", null));
        ClickEventsConfig.StringToClickEventsDegradationLevelConverter conv =
                new ClickEventsConfig.StringToClickEventsDegradationLevelConverter();
        assertThat(conv.convert("  ")).isNull();
        assertThat(conv.convert("shedding")).isEqualTo(ClickEventsDegradationLevel.SHEDDING);
    }

    @Test
    void entersSheddingOnQueueHighWatermarkRecoversAfterCooldownAndFlushesByThresholds() throws Exception {
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        CountDownLatch dispatcherEntered = new CountDownLatch(1);
        CountDownLatch releaseDispatcher = new CountDownLatch(1);
        List<ClickStatsBatchMessage> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        ClickEventsProperties props = new ClickEventsProperties(
                ClickEventsProperties.Mode.ROCKETMQ, 10, Duration.ofMillis(50), 1, 500, Duration.ofSeconds(2)
        );
        ClickEventsDegradationController controller = new ClickEventsDegradationController(
                ClickEventsDegradationProperties.defaults(), registry, clock
        );

        ClickStatsBatchDispatcher blockingDispatcher = message -> {
            dispatched.add(message);
            if (dispatched.size() == 1) {
                dispatcherEntered.countDown();
                try {
                    releaseDispatcher.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        try (AsyncAggregatingClickPublisher publisher = new AsyncAggregatingClickPublisher(
                props, blockingDispatcher, controller, registry, clock
        )) {
            assertThat(publisher.getPhase()).isZero();
            publisher.flushNow(); // flush when not running is safe no-op
            publisher.start();

            publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Blk00001", "curl/8.7.1"));
            assertThat(dispatcherEntered.await(2, TimeUnit.SECONDS)).isTrue();

            for (int i = 0; i < 9; i++) {
                publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Fil00001", "curl/8.7.1"));
            }
            // Queue is 9/10 (>= 0.85) -> enters SHEDDING
            publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Shd00001", "curl/8.7.1"));
            publisher.recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "Shd00002", "curl/8.7.1"));
            assertThat(controller.currentLevel()).isEqualTo(ClickEventsDegradationLevel.SHEDDING);

            releaseDispatcher.countDown();
            publisher.flushNow();
            assertThat(publisher.queueSize()).isZero();

            // Advance past recoveryCooldown -> idle worker tick recovers back to NORMAL
            clock.advance(Duration.ofSeconds(6));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (controller.currentLevel() != ClickEventsDegradationLevel.NORMAL && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(controller.currentLevel()).isEqualTo(ClickEventsDegradationLevel.NORMAL);

            // Interval-based flush when below maxBatchEvents
            CountDownLatch intervalFlushed = new CountDownLatch(1);
            ClickEventsProperties intervalProps = new ClickEventsProperties(
                    ClickEventsProperties.Mode.ROCKETMQ, 64, Duration.ofMillis(60), 100, 100, Duration.ofSeconds(2)
            );
            try (AsyncAggregatingClickPublisher intervalPub = new AsyncAggregatingClickPublisher(
                    intervalProps, msg -> intervalFlushed.countDown(), controller, new SimpleMeterRegistry(), clock
            )) {
                intervalPub.start();
                String overlongBizId = "b".repeat(127) + "\uD83D\uDE00tail";
                intervalPub.recordClick(new ClickEventCommand("default", "MARKETING", overlongBizId, "Int00001", "wrk/4.2.0"));
                assertThat(intervalFlushed.await(2, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    private static double counter(SimpleMeterRegistry registry, String name, String result) {
        return registry.get(name).tag(AsyncAggregatingClickPublisher.RESULT_TAG, result).counter().count();
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration duration) {
            current.updateAndGet(now -> now.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
