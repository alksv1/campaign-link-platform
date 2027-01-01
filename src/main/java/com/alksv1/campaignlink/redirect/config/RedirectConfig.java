package com.alksv1.campaignlink.redirect.config;

import com.alksv1.campaignlink.redirect.cache.BloomFilterProperties;
import com.alksv1.campaignlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.redirect.cache.RouteInvalidationPubSubProperties;
import com.alksv1.campaignlink.redirect.cache.SingleflightProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.time.Clock;
import java.time.ZoneId;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
        AtomicInteger threadSequence = new AtomicInteger(1);
        ThreadFactory daemonThreadFactory = runnable -> {
            Thread thread = new Thread(runnable, "l1-route-refresh-" + threadSequence.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(
                properties.refreshThreads(),
                properties.refreshThreads(),
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(properties.refreshQueueCapacity()),
                daemonThreadFactory,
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
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(broadcaster, ChannelTopic.of(properties.channel()));
        return container;
    }
}
