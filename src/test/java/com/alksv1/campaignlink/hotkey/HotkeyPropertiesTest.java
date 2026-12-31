package com.alksv1.campaignlink.hotkey;

import com.alksv1.campaignlink.hotkey.config.HotkeyConfig;
import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.service.impl.HeavyKeeperHotkeyDetector;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HotkeyPropertiesTest {

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:hotkey_default_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false"
    })
    class DefaultBinding {

        @Autowired
        private HotkeyProperties properties;

        @Autowired
        private HeavyKeeperHotkeyDetector detector;

        @Autowired
        private MeterRegistry meterRegistry;

        @Test
        void bindsDefaultPropertiesAndPreRegistersHotkeyMeters() {
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.depth()).isEqualTo(HotkeyProperties.DEFAULT_DEPTH);
            assertThat(properties.width()).isEqualTo(HotkeyProperties.DEFAULT_WIDTH);
            assertThat(properties.topK()).isEqualTo(HotkeyProperties.DEFAULT_TOP_K);
            assertThat(properties.decayBase()).isEqualTo(HotkeyProperties.DEFAULT_DECAY_BASE);
            assertThat(properties.halfLifeInterval()).isEqualTo(HotkeyProperties.DEFAULT_HALF_LIFE_INTERVAL);
            assertThat(properties.sampleQueueCapacity()).isEqualTo(HotkeyProperties.DEFAULT_SAMPLE_QUEUE_CAPACITY);
            assertThat(properties.sampleRate()).isEqualTo(HotkeyProperties.DEFAULT_SAMPLE_RATE);
            assertThat(properties.shutdownTimeout()).isEqualTo(HotkeyProperties.DEFAULT_SHUTDOWN_TIMEOUT);

            assertThat(detector.isRunning()).isTrue();
            assertThat(detector.getPhase()).isEqualTo(-50);
            assertThat(meterRegistry.find(HeavyKeeperHotkeyDetector.SAMPLES_METRIC)
                    .tag(HeavyKeeperHotkeyDetector.RESULT_TAG, "enqueued").counter()).isNotNull();
            assertThat(meterRegistry.find(HeavyKeeperHotkeyDetector.SAMPLES_METRIC)
                    .tag(HeavyKeeperHotkeyDetector.RESULT_TAG, "dropped_queue_full").counter()).isNotNull();
            assertThat(meterRegistry.find(HeavyKeeperHotkeyDetector.SAMPLES_METRIC)
                    .tag(HeavyKeeperHotkeyDetector.RESULT_TAG, "dropped_shutdown").counter()).isNotNull();
            assertThat(meterRegistry.find(HeavyKeeperHotkeyDetector.SAMPLES_METRIC)
                    .tag(HeavyKeeperHotkeyDetector.RESULT_TAG, "skipped_sampling").counter()).isNotNull();
            assertThat(meterRegistry.find(HeavyKeeperHotkeyDetector.DECAYS_METRIC).counter()).isNotNull();
            assertThat(meterRegistry.find(HeavyKeeperHotkeyDetector.QUEUE_SIZE_METRIC).gauge()).isNotNull();
            assertThat(meterRegistry.find(HeavyKeeperHotkeyDetector.TRACKED_COUNT_METRIC).gauge()).isNotNull();
            assertThat(meterRegistry.find(HeavyKeeperHotkeyDetector.TOP1_COUNT_METRIC).gauge()).isNotNull();
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:hotkey_override_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "HOTKEY_ENABLED=false",
            "HOTKEY_DEPTH=6",
            "HOTKEY_WIDTH=2048",
            "HOTKEY_TOP_K=100",
            "HOTKEY_DECAY_BASE=1.15",
            "HOTKEY_HALF_LIFE_INTERVAL=30s",
            "HOTKEY_SAMPLE_QUEUE_CAPACITY=4096",
            "HOTKEY_SAMPLE_RATE=4",
            "HOTKEY_SHUTDOWN_TIMEOUT=5s"
    })
    class EnvOverrideBinding {

        @Autowired
        private HotkeyProperties properties;

        @Autowired
        private HeavyKeeperHotkeyDetector detector;

        @Test
        void bindsAllEnvPlaceholderOverridesAndSkipsWorkerWhenDisabled() {
            assertThat(properties.enabled()).isFalse();
            assertThat(properties.depth()).isEqualTo(6);
            assertThat(properties.width()).isEqualTo(2048);
            assertThat(properties.topK()).isEqualTo(100);
            assertThat(properties.decayBase()).isEqualTo(1.15);
            assertThat(properties.halfLifeInterval()).isEqualTo(Duration.ofSeconds(30));
            assertThat(properties.sampleQueueCapacity()).isEqualTo(4096);
            assertThat(properties.sampleRate()).isEqualTo(4);
            assertThat(properties.shutdownTimeout()).isEqualTo(Duration.ofSeconds(5));

            assertThat(detector.isRunning()).isFalse();
        }
    }

    @Test
    void validatesBoundariesDuringSpringBindingAndDirectConstruction() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(HotkeyConfig.class);

        // 有效下界
        runner.withPropertyValues(
                "campaign-link.hotkey.enabled=true",
                "campaign-link.hotkey.depth=2",
                "campaign-link.hotkey.width=64",
                "campaign-link.hotkey.top-k=1",
                "campaign-link.hotkey.decay-base=1.0001",
                "campaign-link.hotkey.half-life-interval=1ms",
                "campaign-link.hotkey.sample-queue-capacity=256",
                "campaign-link.hotkey.sample-rate=1",
                "campaign-link.hotkey.shutdown-timeout=1ms"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            HotkeyProperties bound = context.getBean(HotkeyProperties.class);
            assertThat(bound.depth()).isEqualTo(2);
            assertThat(bound.width()).isEqualTo(64);
            assertThat(bound.topK()).isEqualTo(1);
            assertThat(bound.decayBase()).isEqualTo(1.0001);
            assertThat(bound.halfLifeInterval()).isEqualTo(Duration.ofMillis(1));
            assertThat(bound.sampleQueueCapacity()).isEqualTo(256);
            assertThat(bound.sampleRate()).isEqualTo(1);
            assertThat(bound.shutdownTimeout()).isEqualTo(Duration.ofMillis(1));
        });

        // 有效上界
        runner.withPropertyValues(
                "campaign-link.hotkey.depth=8",
                "campaign-link.hotkey.width=65536",
                "campaign-link.hotkey.top-k=1000",
                "campaign-link.hotkey.decay-base=2.0",
                "campaign-link.hotkey.sample-queue-capacity=262144",
                "campaign-link.hotkey.sample-rate=1000"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            HotkeyProperties bound = context.getBean(HotkeyProperties.class);
            assertThat(bound.depth()).isEqualTo(8);
            assertThat(bound.width()).isEqualTo(65536);
            assertThat(bound.topK()).isEqualTo(1000);
            assertThat(bound.decayBase()).isEqualTo(2.0);
            assertThat(bound.sampleQueueCapacity()).isEqualTo(262144);
            assertThat(bound.sampleRate()).isEqualTo(1000);
        });

        // 绑定期越界拒绝
        runner.withPropertyValues("campaign-link.hotkey.depth=1")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.depth=9")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.width=63")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.width=65537")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.top-k=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.top-k=1001")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.decay-base=1.0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.decay-base=2.01")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.half-life-interval=0s")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.sample-queue-capacity=255")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.sample-queue-capacity=262145")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.sample-rate=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.sample-rate=1001")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.hotkey.shutdown-timeout=-1s")
                .run(context -> assertThat(context).hasFailed());

        // 直接构造期全量不变式校验
        HotkeyProperties defaults = HotkeyProperties.defaults();
        assertThat(defaults.enabled()).isTrue();
        Duration okHalfLife = Duration.ofSeconds(10);
        Duration okShutdown = Duration.ofSeconds(2);

        assertThatThrownBy(() -> new HotkeyProperties(true, 1, 1024, 50, 1.08, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 9, 1024, 50, 1.08, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 63, 50, 1.08, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 65537, 50, 1.08, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 0, 1.08, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 1001, 1.08, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, Double.NaN, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, Double.POSITIVE_INFINITY, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, Double.NEGATIVE_INFINITY, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.0, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 2.01, okHalfLife, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, null, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, Duration.ZERO, 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, Duration.ofMillis(-1), 16384, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, okHalfLife, 255, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, okHalfLife, 262145, 1, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, okHalfLife, 16384, 0, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, okHalfLife, 16384, 1001, okShutdown))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, okHalfLife, 16384, 1, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, okHalfLife, 16384, 1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyProperties(true, 4, 1024, 50, 1.08, okHalfLife, 16384, 1, Duration.ofMillis(-5)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validatesHotkeyEntryInvariants() {
        HotkeyEntry valid = new HotkeyEntry("AbCd1234", 42L);
        assertThat(valid.key()).isEqualTo("AbCd1234");
        assertThat(valid.estimatedCount()).isEqualTo(42L);

        assertThatThrownBy(() -> new HotkeyEntry(null, 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyEntry("", 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyEntry("   ", 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyEntry("AbCd1234", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HotkeyEntry("AbCd1234", -10L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
