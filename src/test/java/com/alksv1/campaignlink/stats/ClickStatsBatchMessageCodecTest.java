package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.support.ClickStatsBatchMessageCodec;
import com.alksv1.campaignlink.stats.support.ClickStatsMessageCodecException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClickStatsBatchMessageCodecTest {

    private final ClickStatsBatchMessageCodec codec = new ClickStatsBatchMessageCodec(new ObjectMapper());

    @Test
    void roundTripsBatchWithMultipleBucketsMinutePrecisionAndUtf8Channel() {
        LocalDateTime minute1 = LocalDateTime.of(2026, 4, 16, 12, 30);
        LocalDateTime minute2 = LocalDateTime.of(2026, 4, 16, 12, 31);
        ClickStatsBatch original = new ClickStatsBatch(
                "batch-utf8-001",
                List.of(
                        new ClickStatsBucket(10L, 101L, "抖音-双11", minute1, "MOBILE", "WECHAT", 42L),
                        new ClickStatsBucket(10L, 102L, "wechat", minute2, "DESKTOP", "CHROME", 7L)
                )
        );

        byte[] encoded = codec.encode(original);
        String json = new String(encoded, StandardCharsets.UTF_8);

        assertThat(json)
                .contains("\"batchId\":\"batch-utf8-001\"")
                .contains("\"channel\":\"抖音-双11\"")
                .contains("2026-04-16T12:30:00")
                .contains("2026-04-16T12:31:00");

        ClickStatsBatch decoded = codec.decode(encoded);
        assertThat(decoded).isEqualTo(original);
        assertThat(decoded.batchId()).isEqualTo("batch-utf8-001");
        assertThat(decoded.buckets()).hasSize(2);
        assertThat(decoded.buckets().get(0).channel()).isEqualTo("抖音-双11");
        assertThat(decoded.buckets().get(0).statMinute()).isEqualTo(minute1);
        assertThat(decoded.buckets().get(1).clickCount()).isEqualTo(7L);
    }

    @Test
    void roundTripsEmptyBucketsBatch() {
        ClickStatsBatch original = new ClickStatsBatch("batch-empty-001", List.of());

        ClickStatsBatch decoded = codec.decode(codec.encode(original));

        assertThat(decoded).isEqualTo(original);
        assertThat(decoded.buckets()).isEmpty();
    }

    @Test
    void rejectsNullMalformedOrInvariantViolatingPayloads() {
        assertThatThrownBy(() -> codec.encode(null))
                .isInstanceOf(ClickStatsMessageCodecException.class);
        assertThatThrownBy(() -> codec.decode(null))
                .isInstanceOf(ClickStatsMessageCodecException.class);
        assertThatThrownBy(() -> codec.decode(new byte[0]))
                .isInstanceOf(ClickStatsMessageCodecException.class);
        assertThatThrownBy(() -> codec.decode("null".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ClickStatsMessageCodecException.class);
        assertThatThrownBy(() -> codec.decode("{not-valid-json".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ClickStatsMessageCodecException.class);
        assertThatThrownBy(() -> codec.decode("{\"batchId\":\"\",\"buckets\":[]}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ClickStatsMessageCodecException.class);
        assertThatThrownBy(() -> codec.decode("{\"batchId\":\"b1\",\"buckets\":null}".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ClickStatsMessageCodecException.class);
        assertThatThrownBy(() -> codec.decode(
                "{\"batchId\":\"b1\",\"buckets\":[{\"campaignId\":0,\"trackingLinkId\":1,\"channel\":\"douyin\",\"statMinute\":\"2026-04-16T12:30:00\",\"deviceType\":\"MOBILE\",\"browserType\":\"CHROME\",\"clickCount\":1}]}"
                        .getBytes(StandardCharsets.UTF_8)
        )).isInstanceOf(ClickStatsMessageCodecException.class);
        assertThatThrownBy(() -> codec.decode(
                "{\"batchId\":\"b1\",\"buckets\":[{\"campaignId\":1,\"trackingLinkId\":1,\"channel\":\"douyin\",\"statMinute\":\"2026-04-16T12:30:00\",\"deviceType\":\"MOBILE\",\"browserType\":\"CHROME\",\"clickCount\":0}]}"
                        .getBytes(StandardCharsets.UTF_8)
        )).isInstanceOf(ClickStatsMessageCodecException.class);
        assertThatThrownBy(() -> codec.decode(
                "{\"batchId\":\"b1\",\"buckets\":[{\"campaignId\":1,\"trackingLinkId\":1,\"channel\":\"douyin\",\"statMinute\":\"invalid-date\",\"deviceType\":\"MOBILE\",\"browserType\":\"CHROME\",\"clickCount\":1}]}"
                        .getBytes(StandardCharsets.UTF_8)
        )).isInstanceOf(ClickStatsMessageCodecException.class);

        ObjectMapper failingMapper = org.mockito.Mockito.mock(ObjectMapper.class);
        org.mockito.Mockito.when(failingMapper.writeValueAsBytes(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new RuntimeException("serialize error"));
        ClickStatsBatchMessageCodec failingCodec = new ClickStatsBatchMessageCodec(failingMapper);
        assertThatThrownBy(() -> failingCodec.encode(new ClickStatsBatch("b-err", List.of())))
                .isInstanceOf(ClickStatsMessageCodecException.class);
    }
}
