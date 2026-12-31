package com.alksv1.campaignlink.hotkey.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * HeavyKeeper 固定内存 Top-K 热点探测器与非阻塞 MPSC 采样队列配置。
 *
 * <p>通过固定 {@code depth * width} 哈希矩阵 + 有界 {@code topK} 最小堆实现严格 {@code O(d*w + K)}
 * 内存占用；配合指数碰撞衰减（{@code decayBase}）与周期半衰期减半（{@code halfLifeInterval}），
 * 在抗扫描污染的同时防止陈旧热点长期霸占 Top-K 榜单。</p>
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.hotkey")
public record HotkeyProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("4") @Min(MIN_DEPTH) @Max(MAX_DEPTH) int depth,
        @DefaultValue("1024") @Min(MIN_WIDTH) @Max(MAX_WIDTH) int width,
        @DefaultValue("50") @Min(MIN_TOP_K) @Max(MAX_TOP_K) int topK,
        @DefaultValue("1.08") double decayBase,
        @DefaultValue("10s") @NotNull Duration halfLifeInterval,
        @DefaultValue("16384") @Min(MIN_SAMPLE_QUEUE_CAPACITY) @Max(MAX_SAMPLE_QUEUE_CAPACITY) int sampleQueueCapacity,
        @DefaultValue("1") @Min(MIN_SAMPLE_RATE) @Max(MAX_SAMPLE_RATE) int sampleRate,
        @DefaultValue("2s") @NotNull Duration shutdownTimeout
) {

    public static final int MIN_DEPTH = 2;
    public static final int MAX_DEPTH = 8;
    public static final int DEFAULT_DEPTH = 4;

    public static final int MIN_WIDTH = 64;
    public static final int MAX_WIDTH = 65536;
    public static final int DEFAULT_WIDTH = 1024;

    public static final int MIN_TOP_K = 1;
    public static final int MAX_TOP_K = 1000;
    public static final int DEFAULT_TOP_K = 50;

    public static final double MIN_DECAY_BASE_EXCLUSIVE = 1.0;
    public static final double MAX_DECAY_BASE = 2.0;
    public static final double DEFAULT_DECAY_BASE = 1.08;

    public static final Duration DEFAULT_HALF_LIFE_INTERVAL = Duration.ofSeconds(10);

    public static final int MIN_SAMPLE_QUEUE_CAPACITY = 256;
    public static final int MAX_SAMPLE_QUEUE_CAPACITY = 262144;
    public static final int DEFAULT_SAMPLE_QUEUE_CAPACITY = 16384;

    public static final int MIN_SAMPLE_RATE = 1;
    public static final int MAX_SAMPLE_RATE = 1000;
    public static final int DEFAULT_SAMPLE_RATE = 1;

    public static final Duration DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(2);

    public HotkeyProperties {
        if (depth < MIN_DEPTH || depth > MAX_DEPTH) {
            throw new IllegalArgumentException(
                    "depth must be in [" + MIN_DEPTH + ", " + MAX_DEPTH + "]"
            );
        }
        if (width < MIN_WIDTH || width > MAX_WIDTH) {
            throw new IllegalArgumentException(
                    "width must be in [" + MIN_WIDTH + ", " + MAX_WIDTH + "]"
            );
        }
        if (topK < MIN_TOP_K || topK > MAX_TOP_K) {
            throw new IllegalArgumentException(
                    "topK must be in [" + MIN_TOP_K + ", " + MAX_TOP_K + "]"
            );
        }
        if (!Double.isFinite(decayBase) || decayBase <= MIN_DECAY_BASE_EXCLUSIVE || decayBase > MAX_DECAY_BASE) {
            throw new IllegalArgumentException(
                    "decayBase must be finite and in (1.0, 2.0]"
            );
        }
        if (halfLifeInterval == null || halfLifeInterval.isZero() || halfLifeInterval.isNegative()) {
            throw new IllegalArgumentException("halfLifeInterval must be a positive duration");
        }
        if (sampleQueueCapacity < MIN_SAMPLE_QUEUE_CAPACITY || sampleQueueCapacity > MAX_SAMPLE_QUEUE_CAPACITY) {
            throw new IllegalArgumentException(
                    "sampleQueueCapacity must be in [" + MIN_SAMPLE_QUEUE_CAPACITY + ", " + MAX_SAMPLE_QUEUE_CAPACITY + "]"
            );
        }
        if (sampleRate < MIN_SAMPLE_RATE || sampleRate > MAX_SAMPLE_RATE) {
            throw new IllegalArgumentException(
                    "sampleRate must be in [" + MIN_SAMPLE_RATE + ", " + MAX_SAMPLE_RATE + "]"
            );
        }
        if (shutdownTimeout == null || shutdownTimeout.isZero() || shutdownTimeout.isNegative()) {
            throw new IllegalArgumentException("shutdownTimeout must be a positive duration");
        }
    }

    public static HotkeyProperties defaults() {
        return new HotkeyProperties(
                true,
                DEFAULT_DEPTH,
                DEFAULT_WIDTH,
                DEFAULT_TOP_K,
                DEFAULT_DECAY_BASE,
                DEFAULT_HALF_LIFE_INTERVAL,
                DEFAULT_SAMPLE_QUEUE_CAPACITY,
                DEFAULT_SAMPLE_RATE,
                DEFAULT_SHUTDOWN_TIMEOUT
        );
    }
}
