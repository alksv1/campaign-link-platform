package com.alksv1.campaignlink.redirect.config;

import com.alksv1.campaignlink.redirect.cache.BloomFilterProperties;
import com.alksv1.campaignlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.redirect.cache.DistributedLockProperties;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.redirect.cache.SingleflightProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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
        DistributedLockProperties.class,
        RedisCircuitBreakerProperties.class,
        DbBacksourceLimiterProperties.class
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
     * <p>
     * 使用固定有界线程数 + 有界 {@link ArrayBlockingQueue} + {@link ThreadPoolExecutor.AbortPolicy}：
     * 队列满时快速拒绝并由调用方保留现有 L1 陈旧条目兜底，防止过期波峰积压任务拖垮 JVM 堆或阻塞跳转热路径；
     * 线程设为守护线程并在 Spring 容器关闭时执行 {@code shutdownNow} 干净退出。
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
}
