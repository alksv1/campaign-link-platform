package com.alksv1.campaignlink.shortlink.messaging;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Objects;

@Component
public class JsonMessageCodec {

    private final ObjectMapper objectMapper;

    public JsonMessageCodec(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public byte[] encode(Object payload) {
        if (payload == null) {
            throw new MessageCodecException("Payload must not be null");
        }
        try {
            return objectMapper.writeValueAsBytes(payload);
        } catch (RuntimeException exception) {
            throw new MessageCodecException("Failed to serialize message payload", exception);
        }
    }

    public <T> T decode(byte[] bytes, Class<T> targetType) {
        Objects.requireNonNull(targetType, "targetType must not be null");
        if (bytes == null || bytes.length == 0) {
            throw new MessageCodecException("Message payload must not be null or empty");
        }
        try {
            T decoded = objectMapper.readValue(bytes, targetType);
            if (decoded == null) {
                throw new MessageCodecException("Decoded payload is null for type " + targetType.getSimpleName());
            }
            return decoded;
        } catch (MessageCodecException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new MessageCodecException(
                    "Failed to deserialize payload as " + targetType.getSimpleName(),
                    exception
            );
        }
    }
}
