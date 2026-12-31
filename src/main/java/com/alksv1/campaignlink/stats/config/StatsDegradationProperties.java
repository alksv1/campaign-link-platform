package com.alksv1.campaignlink.stats.config;

import com.alksv1.campaignlink.stats.model.StatsDegradationLevel;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * 异步点击统计三级降级（Level 0/1/2）与背压自保护配置。
 *
 * <p>通过队列水位滞回（hysteresis）与连续分发失败熔断实现平滑自动降级和防抖动恢复，
 * 同时支持 {@code forcedLevel} 静态覆盖用于运维紧急开关、压测 A/B 对比与混沌演练。</p>
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.stats.degradation")
public record StatsDegradationProperties(
        @DefaultValue("true") boolean enabled,
        StatsDegradationLevel forcedLevel,
        @DefaultValue("0.60") double level1EnterRatio,
        @DefaultValue("0.40") double level1ExitRatio,
        @DefaultValue("0.85") double level2EnterRatio,
        @DefaultValue("0.50") double level2ExitRatio,
        @DefaultValue("0.10") double level1ChannelSampleRate,
        @DefaultValue("3") @Min(1) int consecutiveFailuresToLevel2,
        @DefaultValue("15s") @NotNull Duration failureCooldown,
        @DefaultValue("5s") @NotNull Duration recoveryCooldown
) {

    public static final double DEFAULT_LEVEL1_ENTER_RATIO = 0.60;
    public static final double DEFAULT_LEVEL1_EXIT_RATIO = 0.40;
    public static final double DEFAULT_LEVEL2_ENTER_RATIO = 0.85;
    public static final double DEFAULT_LEVEL2_EXIT_RATIO = 0.50;
    public static final double DEFAULT_LEVEL1_CHANNEL_SAMPLE_RATE = 0.10;
    public static final int DEFAULT_CONSECUTIVE_FAILURES_TO_LEVEL2 = 3;
    public static final Duration DEFAULT_FAILURE_COOLDOWN = Duration.ofSeconds(15);
    public static final Duration DEFAULT_RECOVERY_COOLDOWN = Duration.ofSeconds(5);

    public StatsDegradationProperties {
        validateFinite("level1EnterRatio", level1EnterRatio);
        validateFinite("level1ExitRatio", level1ExitRatio);
        validateFinite("level2EnterRatio", level2EnterRatio);
        validateFinite("level2ExitRatio", level2ExitRatio);
        validateFinite("level1ChannelSampleRate", level1ChannelSampleRate);

        if (level1ExitRatio <= 0.0 || level1ExitRatio >= level1EnterRatio) {
            throw new IllegalArgumentException(
                    "level1ExitRatio must satisfy 0 < level1ExitRatio < level1EnterRatio"
            );
        }
        if (level1EnterRatio >= level2EnterRatio || level2EnterRatio > 1.0) {
            throw new IllegalArgumentException(
                    "level1EnterRatio and level2EnterRatio must satisfy level1EnterRatio < level2EnterRatio <= 1.0"
            );
        }
        if (level2ExitRatio <= 0.0 || level2ExitRatio >= level2EnterRatio) {
            throw new IllegalArgumentException(
                    "level2ExitRatio must satisfy 0 < level2ExitRatio < level2EnterRatio"
            );
        }
        if (level1ChannelSampleRate <= 0.0 || level1ChannelSampleRate > 1.0) {
            throw new IllegalArgumentException(
                    "level1ChannelSampleRate must be in (0.0, 1.0]"
            );
        }
        if (consecutiveFailuresToLevel2 < 1) {
            throw new IllegalArgumentException(
                    "consecutiveFailuresToLevel2 must be greater than or equal to 1"
            );
        }
        if (failureCooldown == null || failureCooldown.isZero() || failureCooldown.isNegative()) {
            throw new IllegalArgumentException(
                    "failureCooldown must be a positive duration"
            );
        }
        if (recoveryCooldown == null || recoveryCooldown.isNegative()) {
            throw new IllegalArgumentException(
                    "recoveryCooldown must be a non-negative duration"
            );
        }
    }

    public static StatsDegradationProperties defaults() {
        return new StatsDegradationProperties(
                true,
                null,
                DEFAULT_LEVEL1_ENTER_RATIO,
                DEFAULT_LEVEL1_EXIT_RATIO,
                DEFAULT_LEVEL2_ENTER_RATIO,
                DEFAULT_LEVEL2_EXIT_RATIO,
                DEFAULT_LEVEL1_CHANNEL_SAMPLE_RATE,
                DEFAULT_CONSECUTIVE_FAILURES_TO_LEVEL2,
                DEFAULT_FAILURE_COOLDOWN,
                DEFAULT_RECOVERY_COOLDOWN
        );
    }

    private static void validateFinite(String name, double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(name + " must be a finite number");
        }
    }
}
