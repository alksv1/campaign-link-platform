package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 基于 Redis Pub/Sub 的跨实例 L1 路由缓存失效广播器。
 * <p>
 * 消息格式为紧凑文本 {@code <instanceId>|<shortCode1>,<shortCode2>,...}：
 * 发送方带入自身实例 ID，接收方忽略本实例回环消息并将其他实例广播的短码立即从本机 {@link LocalRouteCache} 驱逐。
 * 发布路径受 {@link RedisCircuitBreaker} 保护且始终 fail-open，不影响已提交的写接口响应。
 */
@Component
public class RouteCacheInvalidationBroadcaster implements MessageListener {

    public static final String PUBLISH_METRIC = "campaignlink.cache.invalidation.pubsub.publish";
    public static final String RECEIVE_METRIC = "campaignlink.cache.invalidation.pubsub.receive";
    public static final String RESULT_TAG = "result";
    public static final int PUBLISH_BATCH_SIZE = 500;

    private static final Logger log = LoggerFactory.getLogger(RouteCacheInvalidationBroadcaster.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final LocalRouteCache localRouteCache;
    private final RedisCircuitBreaker circuitBreaker;
    private final RouteInvalidationPubSubProperties properties;
    private final String instanceId;

    private final Counter publishSuccessCounter;
    private final Counter publishFailedCounter;
    private final Counter publishSkippedCounter;
    private final Counter receiveEvictedCounter;
    private final Counter receiveIgnoredSelfCounter;

    @Autowired
    public RouteCacheInvalidationBroadcaster(
            StringRedisTemplate stringRedisTemplate,
            LocalRouteCache localRouteCache,
            RedisCircuitBreaker circuitBreaker,
            RouteInvalidationPubSubProperties properties,
            MeterRegistry meterRegistry
    ) {
        this(stringRedisTemplate, localRouteCache, circuitBreaker, properties, meterRegistry, UUID.randomUUID().toString());
    }

    RouteCacheInvalidationBroadcaster(
            StringRedisTemplate stringRedisTemplate,
            LocalRouteCache localRouteCache,
            RedisCircuitBreaker circuitBreaker,
            RouteInvalidationPubSubProperties properties,
            MeterRegistry meterRegistry,
            String instanceId
    ) {
        this.stringRedisTemplate = Objects.requireNonNull(stringRedisTemplate, "stringRedisTemplate must not be null");
        this.localRouteCache = Objects.requireNonNull(localRouteCache, "localRouteCache must not be null");
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId must not be null");

        this.publishSuccessCounter = Counter.builder(PUBLISH_METRIC)
                .description("Number of Redis Pub/Sub route invalidation publish attempts")
                .tag(RESULT_TAG, "success")
                .register(meterRegistry);
        this.publishFailedCounter = Counter.builder(PUBLISH_METRIC)
                .description("Number of Redis Pub/Sub route invalidation publish attempts")
                .tag(RESULT_TAG, "failed")
                .register(meterRegistry);
        this.publishSkippedCounter = Counter.builder(PUBLISH_METRIC)
                .description("Number of Redis Pub/Sub route invalidation publish attempts")
                .tag(RESULT_TAG, "skipped")
                .register(meterRegistry);
        this.receiveEvictedCounter = Counter.builder(RECEIVE_METRIC)
                .description("Number of Redis Pub/Sub route invalidation messages handled")
                .tag(RESULT_TAG, "evicted")
                .register(meterRegistry);
        this.receiveIgnoredSelfCounter = Counter.builder(RECEIVE_METRIC)
                .description("Number of Redis Pub/Sub route invalidation messages handled")
                .tag(RESULT_TAG, "ignored_self")
                .register(meterRegistry);
    }

    public void publish(Collection<String> shortCodes) {
        if (!properties.enabled() || shortCodes == null || shortCodes.isEmpty()) {
            return;
        }
        List<String> validCodes = shortCodes.stream()
                .filter(code -> code != null && !code.isBlank())
                .distinct()
                .toList();
        if (validCodes.isEmpty()) {
            return;
        }

        for (int start = 0; start < validCodes.size(); start += PUBLISH_BATCH_SIZE) {
            if (!circuitBreaker.tryAcquirePermission()) {
                publishSkippedCounter.increment();
                log.debug("Redis 熔断器已打开，短路跳过 L1 失效广播发布: channel={}", properties.channel());
                break;
            }
            int end = Math.min(start + PUBLISH_BATCH_SIZE, validCodes.size());
            String payload = instanceId + "|" + String.join(",", validCodes.subList(start, end));
            try {
                stringRedisTemplate.convertAndSend(properties.channel(), payload);
                circuitBreaker.onSuccess();
                publishSuccessCounter.increment();
            } catch (RuntimeException exception) {
                circuitBreaker.onFailure(exception);
                publishFailedCounter.increment();
                log.warn(
                        "发布跨实例 L1 路由缓存失效广播失败，已忽略: channel={}, batchSize={}",
                        properties.channel(),
                        end - start,
                        exception
                );
            }
        }
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        if (message == null || message.getBody() == null || message.getBody().length == 0) {
            return;
        }
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        int separatorIndex = payload.indexOf('|');
        if (separatorIndex <= 0 || separatorIndex >= payload.length() - 1) {
            return;
        }
        String senderId = payload.substring(0, separatorIndex);
        if (instanceId.equals(senderId)) {
            receiveIgnoredSelfCounter.increment();
            return;
        }
        List<String> shortCodes = Arrays.stream(payload.substring(separatorIndex + 1).split(","))
                .map(String::trim)
                .filter(code -> !code.isEmpty())
                .toList();
        if (shortCodes.isEmpty()) {
            return;
        }
        localRouteCache.evictAll(shortCodes);
        receiveEvictedCounter.increment();
    }

    String instanceId() {
        return instanceId;
    }
}
