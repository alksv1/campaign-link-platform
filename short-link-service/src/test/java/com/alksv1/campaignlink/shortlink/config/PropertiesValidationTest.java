package com.alksv1.campaignlink.shortlink.config;

import com.alksv1.campaignlink.shortlink.click.ClickEventsDegradationProperties;
import com.alksv1.campaignlink.shortlink.click.ClickEventsProperties;
import com.alksv1.campaignlink.shortlink.click.ClickEventsRocketMqProperties;
import com.alksv1.campaignlink.shortlink.redirect.cache.BloomFilterProperties;
import com.alksv1.campaignlink.shortlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.shortlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.shortlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteInvalidationPubSubProperties;
import com.alksv1.campaignlink.shortlink.sync.PolicySyncRocketMqProperties;
import com.alksv1.campaignlink.shortlink.web.InternalAuthProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PropertiesValidationTest {

    @Test
    void validatesAllConfigurationPropertyGuards() {
        // BloomFilterProperties
        BloomFilterProperties bloomDefaultRecovery = new BloomFilterProperties(true, "sl:b", 100, 0.01, true, 10);
        assertThat(bloomDefaultRecovery.recoveryIntervalMs()).isEqualTo(30_000L);
        assertThatThrownBy(() -> new BloomFilterProperties(true, " ", 100, 0.01, true, 10, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "k", 0, 0.01, true, 10, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "k", 100, 1.0, true, 10, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "k", 100, 0.01, true, 0, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "k", 100, 0.01, true, 10, 0))
                .isInstanceOf(IllegalArgumentException.class);

        // L1/L2/PubSub/Limiter/Auth
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10, 10, true, -1, 0, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10, 10, true, 0, -1, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10, 10, true, 0, 0, 0, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10, 10, true, 0, 0, 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, " ", 300, 60))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, "sl:", 0, 60))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, "sl:", 300, -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RouteInvalidationPubSubProperties(true, " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DbBacksourceLimiterProperties(true, 0, Duration.ofMillis(10), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DbBacksourceLimiterProperties(true, 1, Duration.ofMillis(-1), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DbBacksourceLimiterProperties(true, 1, Duration.ofMillis(10), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InternalAuthProperties(" "))
                .isInstanceOf(IllegalArgumentException.class);

        // ClickEventsProperties & Degradation & RocketMQ
        assertThatThrownBy(() -> new ClickEventsProperties(null, 10, Duration.ofMillis(100), 10, 10, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsProperties(ClickEventsProperties.Mode.DISABLED, 0, Duration.ofMillis(100), 10, 10, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsProperties(ClickEventsProperties.Mode.DISABLED, 10, Duration.ofMillis(10), 10, 10, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsProperties(ClickEventsProperties.Mode.DISABLED, 10, Duration.ofMillis(100), 0, 10, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsProperties(ClickEventsProperties.Mode.DISABLED, 10, Duration.ofMillis(100), 10, 0, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsProperties(ClickEventsProperties.Mode.DISABLED, 10, Duration.ofMillis(100), 10, 10, Duration.ofMillis(10)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new ClickEventsDegradationProperties(true, null, Double.NaN, 0.5, 3, Duration.ofSeconds(5), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsDegradationProperties(true, null, 0.5, 0.8, 3, Duration.ofSeconds(5), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsDegradationProperties(true, null, 0.85, 0.5, 0, Duration.ofSeconds(5), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsDegradationProperties(true, null, 0.85, 0.5, 3, Duration.ZERO, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsDegradationProperties(true, null, 0.85, 0.5, 3, Duration.ofSeconds(5), Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new ClickEventsRocketMqProperties(" ", "t", "g", Duration.ofSeconds(1), 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsRocketMqProperties("a:1", "t", "g", Duration.ZERO, 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickEventsRocketMqProperties("a:1", "t", "g", Duration.ofSeconds(1), 9, false))
                .isInstanceOf(IllegalArgumentException.class);

        // PolicySyncRocketMqProperties
        assertThatThrownBy(() -> new PolicySyncRocketMqProperties(true, " ", "t", "*", "g", 1, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncRocketMqProperties(false, "", " ", "*", "g", 1, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncRocketMqProperties(false, "", "t", "*", "g", 0, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncRocketMqProperties(false, "", "t", "*", "g", 4, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncRocketMqProperties(false, "", "t", "*", "g", 1, 2, 0, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncRocketMqProperties(false, "", "t", "*", "g", 1, 2, 4, -1, false))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
