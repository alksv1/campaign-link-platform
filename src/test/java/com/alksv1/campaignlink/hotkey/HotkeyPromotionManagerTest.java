package com.alksv1.campaignlink.hotkey;

import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.model.HotkeyState;
import com.alksv1.campaignlink.hotkey.model.HotkeyStatus;
import com.alksv1.campaignlink.hotkey.service.impl.DefaultHotkeyPromotionManager;
import com.alksv1.campaignlink.hotkey.service.impl.HeavyKeeperHotkeyDetector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HotkeyPromotionManagerTest {

    private static final Instant T0 = Instant.parse("2026-06-15T10:00:00Z");

    @Test
    void enforcesFullHysteresisLifecycleMinHoldCoolingAndRePromotionDeterministically() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(T0);
        HotkeyProperties props = new HotkeyProperties(
                true, 4, 256, 50, 1.08, Duration.ofSeconds(10), 1024, 1, Duration.ofSeconds(2),
                true, 200L, 100L, Duration.ofSeconds(15), Duration.ofSeconds(10), 120L
        );
        DefaultHotkeyPromotionManager manager = new DefaultHotkeyPromotionManager(props, registry, clock);

        // 低于晋升阈值 T_up=200 时保持 COLD
        manager.reconcile(List.of(new HotkeyEntry("Hot00001", 199L)));
        assertThat(manager.isHot("Hot00001")).isFalse();
        assertThat(manager.stateOf("Hot00001")).isEqualTo(HotkeyState.COLD);
        assertThat(manager.statusOf("Hot00001")).isEmpty();
        assertThat(manager.activeHotCount()).isZero();
        assertThat(manager.coolingCount()).isZero();

        // 达到 T_up=200：COLD -> HOT_L1
        manager.reconcile(List.of(new HotkeyEntry("Hot00001", 200L)));
        assertThat(manager.isHot("Hot00001")).isTrue();
        assertThat(manager.stateOf("Hot00001")).isEqualTo(HotkeyState.HOT_L1);
        assertThat(manager.activeHotCount()).isEqualTo(1);
        assertThat(manager.coolingCount()).isZero();
        assertThat(manager.statusOf("Hot00001")).hasValueSatisfying(status -> {
            assertThat(status.shortCode()).isEqualTo("Hot00001");
            assertThat(status.estimatedCount()).isEqualTo(200L);
            assertThat(status.state()).isEqualTo(HotkeyState.HOT_L1);
            assertThat(status.promotedAt()).isEqualTo(T0);
            assertThat(status.coolingStartedAt()).isNull();
            assertThat(status.lastUpdatedAt()).isEqualTo(T0);
        });
        assertThat(transitionCount(registry, HotkeyState.COLD, HotkeyState.HOT_L1)).isEqualTo(1.0);
        assertThat(gaugeValue(registry, DefaultHotkeyPromotionManager.ACTIVE_COUNT_METRIC)).isEqualTo(1.0);
        assertThat(gaugeValue(registry, DefaultHotkeyPromotionManager.COOLING_COUNT_METRIC)).isZero();

        // 落在滞回带 (T_down=100, T_up=200) 内：即便已超过 minHoldDuration 也保持 HOT_L1
        clock.advance(Duration.ofSeconds(20));
        manager.reconcile(List.of(new HotkeyEntry("Hot00001", 101L)));
        assertThat(manager.isHot("Hot00001")).isTrue();
        assertThat(manager.stateOf("Hot00001")).isEqualTo(HotkeyState.HOT_L1);
        assertThat(manager.statusOf("Hot00001")).hasValueSatisfying(status -> {
            assertThat(status.estimatedCount()).isEqualTo(101L);
            assertThat(status.promotedAt()).isEqualTo(T0);
            assertThat(status.lastUpdatedAt()).isEqualTo(T0.plusSeconds(20));
        });

        // 新晋升一个短码，验证 minHoldDuration=15s 约束
        Instant tPromote2 = clock.instant();
        manager.reconcile(List.of(
                new HotkeyEntry("Hot00001", 150L),
                new HotkeyEntry("Hot00002", 250L)
        ));
        assertThat(manager.isHot("Hot00002")).isTrue();
        assertThat(manager.activeHotCount()).isEqualTo(2);

        // 14 秒时 Hot00002 跌破 T_down=100，但未满 minHoldDuration=15s，仍保持 HOT_L1
        clock.advance(Duration.ofSeconds(14));
        manager.reconcile(List.of(
                new HotkeyEntry("Hot00001", 150L),
                new HotkeyEntry("Hot00002", 50L)
        ));
        assertThat(manager.isHot("Hot00002")).isTrue();
        assertThat(manager.stateOf("Hot00002")).isEqualTo(HotkeyState.HOT_L1);
        assertThat(transitionCount(registry, HotkeyState.HOT_L1, HotkeyState.COOLING)).isZero();

        // 到达第 15 秒且 <= T_down：HOT_L1 -> COOLING，isHot 变为 false
        clock.advance(Duration.ofSeconds(1));
        Instant tCoolStart = clock.instant();
        manager.reconcile(List.of(
                new HotkeyEntry("Hot00001", 150L),
                new HotkeyEntry("Hot00002", 50L)
        ));
        assertThat(manager.isHot("Hot00002")).isFalse();
        assertThat(manager.stateOf("Hot00002")).isEqualTo(HotkeyState.COOLING);
        assertThat(manager.activeHotCount()).isEqualTo(1);
        assertThat(manager.coolingCount()).isEqualTo(1);
        assertThat(manager.statusOf("Hot00002")).hasValueSatisfying(status -> {
            assertThat(status.promotedAt()).isEqualTo(tPromote2);
            assertThat(status.coolingStartedAt()).isEqualTo(tCoolStart);
            assertThat(status.estimatedCount()).isEqualTo(50L);
        });
        assertThat(transitionCount(registry, HotkeyState.HOT_L1, HotkeyState.COOLING)).isEqualTo(1.0);
        assertThat(gaugeValue(registry, DefaultHotkeyPromotionManager.ACTIVE_COUNT_METRIC)).isEqualTo(1.0);
        assertThat(gaugeValue(registry, DefaultHotkeyPromotionManager.COOLING_COUNT_METRIC)).isEqualTo(1.0);

        // 冷却期内（5s < 10s）流量反弹至 >= T_up=200：立即 COOLING -> HOT_L1
        clock.advance(Duration.ofSeconds(5));
        Instant tRePromote = clock.instant();
        manager.reconcile(List.of(
                new HotkeyEntry("Hot00001", 150L),
                new HotkeyEntry("Hot00002", 220L)
        ));
        assertThat(manager.isHot("Hot00002")).isTrue();
        assertThat(manager.stateOf("Hot00002")).isEqualTo(HotkeyState.HOT_L1);
        assertThat(manager.activeHotCount()).isEqualTo(2);
        assertThat(manager.coolingCount()).isZero();
        assertThat(manager.statusOf("Hot00002")).hasValueSatisfying(status -> {
            assertThat(status.promotedAt()).isEqualTo(tRePromote);
            assertThat(status.coolingStartedAt()).isNull();
        });
        assertThat(transitionCount(registry, HotkeyState.COOLING, HotkeyState.HOT_L1)).isEqualTo(1.0);

        // Hot00001 与 Hot00002 跌出 Top-K（空快照），满 minHoldDuration=15s 后进入 COOLING
        clock.advance(Duration.ofSeconds(15));
        manager.reconcile(List.of());
        assertThat(manager.activeHotCount()).isZero();
        assertThat(manager.coolingCount()).isEqualTo(2);
        assertThat(manager.stateOf("Hot00001")).isEqualTo(HotkeyState.COOLING);
        assertThat(manager.stateOf("Hot00002")).isEqualTo(HotkeyState.COOLING);
        assertThat(manager.activeAndCoolingStatuses()).hasSize(2);

        // 冷却期 9s (< 10s) 仍停留在 COOLING
        clock.advance(Duration.ofSeconds(9));
        manager.reconcile(List.of());
        assertThat(manager.coolingCount()).isEqualTo(2);
        assertThat(transitionCount(registry, HotkeyState.COOLING, HotkeyState.COLD)).isZero();

        // 满冷却期 10s：COOLING -> COLD 并从追踪表彻底移除以维持有界内存
        clock.advance(Duration.ofSeconds(1));
        manager.reconcile(List.of());
        assertThat(manager.activeHotCount()).isZero();
        assertThat(manager.coolingCount()).isZero();
        assertThat(manager.activeAndCoolingStatuses()).isEmpty();
        assertThat(manager.stateOf("Hot00001")).isEqualTo(HotkeyState.COLD);
        assertThat(manager.statusOf("Hot00001")).isEmpty();
        assertThat(transitionCount(registry, HotkeyState.COOLING, HotkeyState.COLD)).isEqualTo(2.0);
        assertThat(gaugeValue(registry, DefaultHotkeyPromotionManager.ACTIVE_COUNT_METRIC)).isZero();
        assertThat(gaugeValue(registry, DefaultHotkeyPromotionManager.COOLING_COUNT_METRIC)).isZero();

        // L1 热点晋升写入计数器与空白输入防护
        manager.recordL1HotPromotion();
        manager.recordL1HotPromotion();
        assertThat(registry.get(DefaultHotkeyPromotionManager.L1_PROMOTIONS_METRIC).counter().count()).isEqualTo(2.0);
        assertThat(manager.isHot(null)).isFalse();
        assertThat(manager.isHot("   ")).isFalse();
        assertThat(manager.stateOf(null)).isEqualTo(HotkeyState.COLD);
        assertThat(manager.stateOf(" ")).isEqualTo(HotkeyState.COLD);
        assertThat(manager.statusOf(null)).isEmpty();
        assertThat(manager.statusOf(" ")).isEmpty();
    }

    @Test
    void staysEmptyWhenHotkeyOrPromotionIsDisabled() {
        SimpleMeterRegistry registry1 = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(T0);
        HotkeyProperties hotkeyDisabled = new HotkeyProperties(
                false, 4, 256, 50, 1.08, Duration.ofSeconds(10), 1024, 1, Duration.ofSeconds(2),
                true, 200L, 100L, Duration.ofSeconds(15), Duration.ofSeconds(10), 120L
        );
        DefaultHotkeyPromotionManager manager1 = new DefaultHotkeyPromotionManager(hotkeyDisabled, registry1, clock);
        manager1.reconcile(List.of(new HotkeyEntry("Hot00001", 1000L)));
        assertThat(manager1.isHot("Hot00001")).isFalse();
        assertThat(manager1.activeHotCount()).isZero();
        assertThat(manager1.coolingCount()).isZero();
        assertThat(transitionCount(registry1, HotkeyState.COLD, HotkeyState.HOT_L1)).isZero();

        SimpleMeterRegistry registry2 = new SimpleMeterRegistry();
        HotkeyProperties promotionDisabled = new HotkeyProperties(
                true, 4, 256, 50, 1.08, Duration.ofSeconds(10), 1024, 1, Duration.ofSeconds(2),
                false, 200L, 100L, Duration.ofSeconds(15), Duration.ofSeconds(10), 120L
        );
        DefaultHotkeyPromotionManager manager2 = new DefaultHotkeyPromotionManager(promotionDisabled, registry2, clock);
        manager2.reconcile(List.of(new HotkeyEntry("Hot00001", 1000L)));
        assertThat(manager2.isHot("Hot00001")).isFalse();
        assertThat(manager2.activeHotCount()).isZero();
        assertThat(manager2.coolingCount()).isZero();
        assertThat(transitionCount(registry2, HotkeyState.COLD, HotkeyState.HOT_L1)).isZero();
    }

    @Test
    void reconcilesPromotionStateMachineAutomaticallyFromHeavyKeeperDetectorOnFlushAndDecay() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(T0);
        HotkeyProperties props = new HotkeyProperties(
                true, 4, 256, 20, 1.08, Duration.ofSeconds(10), 1024, 1, Duration.ofSeconds(2),
                true, 200L, 100L, Duration.ofSeconds(15), Duration.ofSeconds(10), 120L
        );
        DefaultHotkeyPromotionManager manager = new DefaultHotkeyPromotionManager(props, registry, clock);

        try (HeavyKeeperHotkeyDetector detector = new HeavyKeeperHotkeyDetector(props, manager, registry, clock)) {
            detector.start();

            for (int i = 0; i < 200; i++) {
                detector.recordAccess("LiveHot1");
            }
            detector.flushNow();
            assertThat(manager.isHot("LiveHot1")).isTrue();
            assertThat(manager.stateOf("LiveHot1")).isEqualTo(HotkeyState.HOT_L1);

            // 10s 后触发半衰期衰减（200 -> 100 <= demoteThreshold），但未满 minHoldDuration=15s，仍为 HOT_L1
            clock.advance(Duration.ofSeconds(10));
            detector.flushNow();
            assertThat(detector.estimateCount("LiveHot1")).isEqualTo(100L);
            assertThat(manager.stateOf("LiveHot1")).isEqualTo(HotkeyState.HOT_L1);

            // 再推进 5s 满 15s（无新采样、未到下一半衰期），flushNow 仍应推进 HOT_L1 -> COOLING
            clock.advance(Duration.ofSeconds(5));
            detector.flushNow();
            assertThat(manager.isHot("LiveHot1")).isFalse();
            assertThat(manager.stateOf("LiveHot1")).isEqualTo(HotkeyState.COOLING);

            // 再推进 10s 满 coolingDuration，flushNow 应推进 COOLING -> COLD
            clock.advance(Duration.ofSeconds(10));
            detector.flushNow();
            assertThat(manager.stateOf("LiveHot1")).isEqualTo(HotkeyState.COLD);
            assertThat(manager.activeHotCount()).isZero();
            assertThat(manager.coolingCount()).isZero();
        }
    }

    @Test
    void validatesHotkeyStatusAndStateTagInvariants() {
        assertThat(HotkeyState.COLD.tagValue()).isEqualTo("cold");
        assertThat(HotkeyState.HOT_L1.tagValue()).isEqualTo("hot_l1");
        assertThat(HotkeyState.COOLING.tagValue()).isEqualTo("cooling");

        assertThatThrownBy(() -> new HotkeyStatus(null, 1L, HotkeyState.HOT_L1, T0, null, T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyStatus("  ", 1L, HotkeyState.HOT_L1, T0, null, T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyStatus("Hot00001", -1L, HotkeyState.HOT_L1, T0, null, T0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyStatus("Hot00001", 1L, null, T0, null, T0))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new HotkeyStatus("Hot00001", 1L, HotkeyState.HOT_L1, T0, null, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void evictsAndSuppressesBlockedShortCodesImmediatelyUntilUnsuppressed() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(T0);
        DefaultHotkeyPromotionManager manager = new DefaultHotkeyPromotionManager(
                HotkeyProperties.defaults(), registry, clock
        );

        manager.reconcile(List.of(
                new HotkeyEntry("HotBan01", 400L),
                new HotkeyEntry("HotKeep1", 350L)
        ));
        assertThat(manager.isHot("HotBan01")).isTrue();
        assertThat(manager.isHot("HotKeep1")).isTrue();
        assertThat(manager.activeHotCount()).isEqualTo(2);

        // evictAll drops target immediately without affecting other hot keys
        manager.evictAll(List.of("HotBan01"));
        assertThat(manager.isHot("HotBan01")).isFalse();
        assertThat(manager.stateOf("HotBan01")).isEqualTo(HotkeyState.COLD);
        assertThat(manager.isHot("HotKeep1")).isTrue();
        assertThat(manager.activeHotCount()).isEqualTo(1);

        // suppressAll prevents re-promotion during ongoing reconcile while blocked
        manager.suppressAll(List.of("HotBan01"));
        manager.reconcile(List.of(
                new HotkeyEntry("HotBan01", 9999L),
                new HotkeyEntry("HotKeep1", 350L)
        ));
        assertThat(manager.isHot("HotBan01")).isFalse();
        assertThat(manager.activeHotCount()).isEqualTo(1);

        // unsuppressAll allows future promotion after unblock
        manager.unsuppressAll(List.of("HotBan01"));
        manager.reconcile(List.of(
                new HotkeyEntry("HotBan01", 500L),
                new HotkeyEntry("HotKeep1", 350L)
        ));
        assertThat(manager.isHot("HotBan01")).isTrue();
        assertThat(manager.activeHotCount()).isEqualTo(2);
    }

    @Test
    void guardsSuppressionAndEvictionByVersionForEachShortCode() {
        DefaultHotkeyPromotionManager manager = new DefaultHotkeyPromotionManager(
                HotkeyProperties.defaults(), new SimpleMeterRegistry(), new MutableClock(T0)
        );
        List<String> codes = List.of("HotBan01");
        List<HotkeyEntry> hot = List.of(new HotkeyEntry("HotBan01", 400L), new HotkeyEntry("HotBan02", 400L));

        manager.unsuppressAll(codes, 2L);
        manager.reconcile(hot);
        manager.suppressAll(List.of("HotBan01", "HotBan02"), 1L);
        assertThat(manager.isHot("HotBan01")).isTrue();
        assertThat(manager.statusOf("HotBan02")).isEmpty();
        manager.reconcile(hot);
        assertThat(manager.isHot("HotBan01")).isTrue();
        assertThat(manager.isHot("HotBan02")).isFalse();

        manager.suppressAll(codes, 3L);
        assertThat(manager.statusOf("HotBan01")).isEmpty();
        manager.unsuppressAll(codes, 2L);
        manager.reconcile(hot);
        assertThat(manager.isHot("HotBan01")).isFalse();

        manager.unsuppressAll(codes, 3L);
        manager.reconcile(hot);
        assertThat(manager.isHot("HotBan01")).isTrue();
    }

    @Test
    void prunesOldestUnblockMarkersWithoutDisplacingActiveSuppression() {
        DefaultHotkeyPromotionManager manager = new DefaultHotkeyPromotionManager(
                HotkeyProperties.defaults(), new SimpleMeterRegistry(), new MutableClock(T0)
        );
        manager.suppressAll(List.of("Blocked"), 1L);
        manager.unsuppressAll(List.of("Oldest", "Retained"), 2L);
        List<String> moreCodes = IntStream.range(1, DefaultHotkeyPromotionManager.MAX_VERSIONS_PER_STATE)
                .mapToObj(i -> "Code" + i)
                .toList();
        manager.unsuppressAll(moreCodes, 2L);

        // 超出容量一条后，只有最早的解封标记已被淘汰。
        manager.suppressAll(List.of("Oldest", "Retained"), 1L);
        manager.reconcile(List.of(
                new HotkeyEntry("Oldest", 400L),
                new HotkeyEntry("Retained", 400L),
                new HotkeyEntry("Blocked", 400L)
        ));
        assertThat(manager.isHot("Oldest")).isFalse();
        assertThat(manager.isHot("Retained")).isTrue();
        assertThat(manager.isHot("Blocked")).isFalse();
    }

    private static double transitionCount(SimpleMeterRegistry registry, HotkeyState from, HotkeyState to) {
        return registry.get(DefaultHotkeyPromotionManager.TRANSITIONS_METRIC)
                .tag(DefaultHotkeyPromotionManager.FROM_TAG, from.tagValue())
                .tag(DefaultHotkeyPromotionManager.TO_TAG, to.tagValue())
                .counter()
                .count();
    }

    private static double gaugeValue(SimpleMeterRegistry registry, String metricName) {
        return registry.get(metricName).gauge().value();
    }

    private static final class MutableClock extends Clock {

        private final AtomicLong epochMillis;
        private final ZoneId zone;

        private MutableClock(Instant initialInstant) {
            this(initialInstant, ZoneOffset.UTC);
        }

        private MutableClock(Instant initialInstant, ZoneId zone) {
            this.epochMillis = new AtomicLong(initialInstant.toEpochMilli());
            this.zone = zone;
        }

        void advance(Duration delta) {
            epochMillis.addAndGet(delta.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant(), zone);
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochMillis.get());
        }
    }
}
