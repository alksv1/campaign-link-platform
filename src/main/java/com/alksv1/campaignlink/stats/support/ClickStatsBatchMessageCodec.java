package com.alksv1.campaignlink.stats.support;

import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Objects;

/**
 * 点击统计聚合批次的 UTF-8 JSON 编解码器。
 *
 * <p>反序列化阶段依赖 {@link ClickStatsBatch} 与 {@link com.alksv1.campaignlink.stats.model.ClickStatsBucket}
 * 的紧凑构造器校验全部业务不变式，并将任意 JSON 损坏或字段非法统一封装为
 * {@link ClickStatsMessageCodecException}，以便 RocketMQ 消费者识别毒丸消息并跳过无限重试。</p>
 */
@Component
public class ClickStatsBatchMessageCodec {

    private final ObjectMapper objectMapper;

    public ClickStatsBatchMessageCodec(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public byte[] encode(ClickStatsBatch batch) {
        if (batch == null) {
            throw new ClickStatsMessageCodecException("ClickStatsBatch must not be null");
        }
        try {
            return objectMapper.writeValueAsBytes(batch);
        } catch (RuntimeException exception) {
            throw new ClickStatsMessageCodecException(
                    "Failed to serialize ClickStatsBatch: batchId=" + batch.batchId(),
                    exception
            );
        }
    }

    public ClickStatsBatch decode(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new ClickStatsMessageCodecException("ClickStatsBatch payload must not be null or empty");
        }
        try {
            ClickStatsBatch batch = objectMapper.readValue(payload, ClickStatsBatch.class);
            if (batch == null) {
                throw new ClickStatsMessageCodecException("ClickStatsBatch payload decoded to null");
            }
            return batch;
        } catch (ClickStatsMessageCodecException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new ClickStatsMessageCodecException("Failed to deserialize ClickStatsBatch payload", exception);
        }
    }
}
