package com.alksv1.campaignlink.shortlink.click;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "short-link.click-events.degradation")
public record ClickEventsDegradationProperties(
        @DefaultValue("true") boolean enabled,
        ClickEventsDegradationLevel forcedLevel,
        @DefaultValue("0.85") double shedEnterRatio,
        @DefaultValue("0.50") double shedExitRatio,
        @DefaultValue("3") @Min(1) int consecutiveFailuresToShed,
        @DefaultValue("15s") @NotNull Duration failureCooldown,
        @DefaultValue("5s") @NotNull Duration recoveryCooldown
) {

    public static final double DEFAULT_SHED_ENTER_RATIO = 0.85;
    public static final double DEFAULT_SHED_EXIT_RATIO = 0.50;
    public static final int DEFAULT_CONSECUTIVE_FAILURES_TO_SHED = 3;
    public static final Duration DEFAULT_FAILURE_COOLDOWN = Duration.ofSeconds(15);
    public static final Duration DEFAULT_RECOVERY_COOLDOWN = Duration.ofSeconds(5);

    public ClickEventsDegradationProperties {
        validateFinite("shedEnterRatio", shedEnterRatio);
        validateFinite("shedExitRatio", shedExitRatio);

        if (shedExitRatio <= 0.0 || shedExitRatio >= shedEnterRatio || shedEnterRatio > 1.0) {
            throw new IllegalArgumentException(
                    "shedExitRatio and shedEnterRatio must satisfy 0 < shedExitRatio < shedEnterRatio <= 1.0"
            );
        }
        if (consecutiveFailuresToShed < 1) {
            throw new IllegalArgumentException("consecutiveFailuresToShed must be greater than or equal to 1");
        }
        if (failureCooldown == null || failureCooldown.isZero() || failureCooldown.isNegative()) {
            throw new IllegalArgumentException("failureCooldown must be a positive duration");
        }
        if (recoveryCooldown == null || recoveryCooldown.isNegative()) {
            throw new IllegalArgumentException("recoveryCooldown must be a non-negative duration");
        }
    }

    public static ClickEventsDegradationProperties defaults() {
        return new ClickEventsDegradationProperties(
                true,
                null,
                DEFAULT_SHED_ENTER_RATIO,
                DEFAULT_SHED_EXIT_RATIO,
                DEFAULT_CONSECUTIVE_FAILURES_TO_SHED,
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
