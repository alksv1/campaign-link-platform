package com.alksv1.campaignlink.redirect.config;

import com.alksv1.campaignlink.redirect.cache.BloomFilterProperties;
import com.alksv1.campaignlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.redirect.cache.RouteInvalidationPubSubProperties;
import com.alksv1.campaignlink.redirect.cache.SingleflightProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.util.backoff.FixedBackOff;

import java.time.Clock;
import java.time.ZoneId;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Configuration
@EnableConfigurationProperties({
        BloomFilterProperties.class,
        L1RouteCacheProperties.class,
        L2RouteCacheProperties.class,
        SingleflightProperties.class,
        RedisCircuitBreakerProperties.class,
        DbBacksourceLimiterProperties.class,
        RouteInvalidationPubSubProperties.class
})
public class RedirectConfig {

    public static final String L1_REFRESH_EXECUTOR_BEAN = "l1RouteRefreshExecutor";

    private static final Logger log = LoggerFactory.getLogger(RedirectConfig.class);
    private static final long PUBSUB_RECOVERY_INTERVAL_MS = 5_000L;
    private static final long PUBSUB_REGISTRATION_WAIT_MS = 500L;
    private static final int PUBSUB_LISTENER_QUEUE_CAPACITY = 256;

    @Bean
    @ConditionalOnMissingBean
    public Clock systemClock(@Value("${campaign-link.time-zone:Asia/Shanghai}") String timeZone) {
        return Clock.system(ZoneId.of(timeZone));
    }

    /**
     * L1 逻辑过期后台异步刷新专用有界守护线程池。
     */
    @Bean(name = L1_REFRESH_EXECUTOR_BEAN, destroyMethod = "shutdownNow")
    public ExecutorService l1RouteRefreshExecutor(L1RouteCacheProperties properties) {
        return new BoundedDaemonExecutor(
                "l1-route-refresh-",
                properties.refreshThreads(),
                properties.refreshQueueCapacity(),
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "campaign-link.cache.invalidation-pubsub",
            name = "enabled",
            havingValue = "true"
    )
    public RedisMessageListenerContainer routeInvalidationListenerContainer(
            RedisConnectionFactory connectionFactory,
            RouteCacheInvalidationBroadcaster broadcaster,
            RouteInvalidationPubSubProperties properties
    ) {
        ExecutorService subscriptionExecutor = new BoundedDaemonExecutor(
                "route-inv-sub-",
                1,
                8,
                new ThreadPoolExecutor.DiscardPolicy()
        );
        ExecutorService listenerExecutor = new BoundedDaemonExecutor(
                "route-inv-msg-",
                1,
                PUBSUB_LISTENER_QUEUE_CAPACITY,
                new ThreadPoolExecutor.DiscardOldestPolicy()
        );
        RedisMessageListenerContainer container = new FailOpenRedisMessageListenerContainer(
                properties.channel(),
                subscriptionExecutor,
                listenerExecutor
        );
        container.setConnectionFactory(connectionFactory);
        container.setSubscriptionExecutor(subscriptionExecutor);
        container.setTaskExecutor(listenerExecutor);
        container.setRecoveryBackoff(new FixedBackOff(PUBSUB_RECOVERY_INTERVAL_MS, FixedBackOff.UNLIMITED_ATTEMPTS));
        container.setMaxSubscriptionRegistrationWaitingTime(PUBSUB_REGISTRATION_WAIT_MS);
        container.setErrorHandler(exception -> log.warn(
                "Redis Pub/Sub L1 路由缓存失效监听处理异常，已忽略: channel={}",
                properties.channel(),
                exception
        ));
        container.addMessageListener(broadcaster, ChannelTopic.of(properties.channel()));
        return container;
    }

    private static final class BoundedDaemonExecutor extends ThreadPoolExecutor {

        BoundedDaemonExecutor(String namePrefix, int threads, int queueCapacity, RejectedExecutionHandler handler) {
            super(
                    threads,
                    threads,
                    0L,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(queueCapacity),
                    daemonThreadFactory(namePrefix),
                    handler
            );
        }

        private static ThreadFactory daemonThreadFactory(String namePrefix) {
            AtomicInteger sequence = new AtomicInteger(1);
            return runnable -> {
                Thread thread = new Thread(runnable, namePrefix + sequence.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            };
        }
    }

    /**
     * fail-open 的 Redis Pub/Sub 监听容器：启动阶段若 Redis 暂时不可达，不阻塞或阻断应用启动，
     * 并在后台按固定间隔重试启动与重连；容器销毁时统一关闭关联的守护线程池。
     */
    private static final class FailOpenRedisMessageListenerContainer extends RedisMessageListenerContainer {

        private final String channel;
        private final ExecutorService subscriptionExecutor;
        private final ExecutorService listenerExecutor;
        private final AtomicBoolean destroyed = new AtomicBoolean(false);
        private final Object retryLock = new Object();
        private ScheduledExecutorService retryScheduler;

        FailOpenRedisMessageListenerContainer(
                String channel,
                ExecutorService subscriptionExecutor,
                ExecutorService listenerExecutor
        ) {
            this.channel = channel;
            this.subscriptionExecutor = subscriptionExecutor;
            this.listenerExecutor = listenerExecutor;
        }

        @Override
        public void start() {
            if (destroyed.get()) {
                return;
            }
            try {
                super.start();
                if (isListening()) {
                    return;
                }
                log.warn(
                        "Redis Pub/Sub L1 失效监听器启动阶段尚未就绪，已 fail-open 放行启动并在后台重试: channel={}",
                        channel
                );
            } catch (RuntimeException exception) {
                log.warn(
                        "Redis Pub/Sub L1 失效监听器启动阶段连接 Redis 失败，已 fail-open 放行启动并在后台重试: channel={}",
                        channel,
                        exception
                );
            }
            stopQuietly();
            if (!destroyed.get()) {
                scheduleRetryStart();
            }
        }

        @Override
        public void stop() {
            shutdownRetryScheduler();
            super.stop();
        }

        private void scheduleRetryStart() {
            synchronized (retryLock) {
                if (destroyed.get() || retryScheduler != null) {
                    return;
                }
                retryScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "route-inv-retry");
                    thread.setDaemon(true);
                    return thread;
                });
                retryScheduler.scheduleWithFixedDelay(
                        this::retryStartOnce,
                        PUBSUB_RECOVERY_INTERVAL_MS,
                        PUBSUB_RECOVERY_INTERVAL_MS,
                        TimeUnit.MILLISECONDS
                );
            }
        }

        private void retryStartOnce() {
            if (destroyed.get() || isListening()) {
                shutdownRetryScheduler();
                return;
            }
            try {
                super.start();
                if (destroyed.get()) {
                    stopQuietly();
                    shutdownRetryScheduler();
                    return;
                }
                if (isListening()) {
                    log.info("Redis Pub/Sub L1 失效监听器后台重连成功: channel={}", channel);
                    shutdownRetryScheduler();
                    return;
                }
            } catch (RuntimeException exception) {
                log.debug("Redis Pub/Sub L1 失效监听器后台重试启动仍未连通，将继续等待下次重试: channel={}", channel, exception);
            }
            stopQuietly();
        }

        private void stopQuietly() {
            try {
                super.stop();
            } catch (RuntimeException ignored) {
                // Reset container started flag before scheduling or repeating retry
            }
        }

        private void shutdownRetryScheduler() {
            synchronized (retryLock) {
                if (retryScheduler != null) {
                    retryScheduler.shutdownNow();
                    retryScheduler = null;
                }
            }
        }

        @Override
        public void destroy() throws Exception {
            destroyed.set(true);
            shutdownRetryScheduler();
            try {
                super.destroy();
            } finally {
                subscriptionExecutor.shutdownNow();
                listenerExecutor.shutdownNow();
            }
        }
    }
}
