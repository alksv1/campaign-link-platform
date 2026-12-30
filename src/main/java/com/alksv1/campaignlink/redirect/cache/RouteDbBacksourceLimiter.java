package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 跳转链路 MySQL 路由回源并发限流器（基于零依赖非公平 {@link Semaphore}）。
 * <p>
 * 核心并发与稳定性设计：
 * <ol>
 *   <li><b>非公平模式优先保障吞吐</b>：使用 {@code new Semaphore(maxConcurrent, false)}，允许刚释放许可或新到达的线程
 *       直接抢占可用许可，减少 AQS 队列频繁挂起/唤醒导致的线程上下文切换开销；在短耗时 MySQL 路由点查场景下，
 *       吞吐量显著优于公平模式，且本组件目标是有界保护数据库连接池而非严格 FIFO 排队；</li>
 *   <li><b>非阻塞 fast-path 与短超时快速失败</b>：启用后一律先尝试无参 {@link Semaphore#tryAcquire()}，
 *       无竞争时零等待直接拿证（即使调用线程已携带中断标记，也能在有空闲许可时直接通过并原样保留中断标记）；
 *       仅在全部许可耗尽且 {@code acquireTimeout > 0} 时才调用 {@link Semaphore#tryAcquire(long, TimeUnit)} 进行有界等待，
 *       {@code acquireTimeout == 0ms} 或等待超时均立即快速降级，避免请求无限堆积拖垮 Tomcat 线程池；</li>
 *   <li><b>严格一次性释放防许可膨胀</b>：每次成功获取许可均返回幂等 {@link Permit} 句柄，在 {@code finally} 中
 *       通过 {@link AtomicBoolean#compareAndSet(boolean, boolean)} 保证至多递减一次 {@code inFlight} 并释放一次信号量许可
 *       （且先递减 {@code inFlight} 再 {@code semaphore.release()}，避免瞬时观测到 {@code inFlight > maxConcurrent}）；
 *       无论 MySQL 查询正常返回还是抛出异常，都不会泄漏许可，也杜绝重复关闭造成的许可膨胀；</li>
 *   <li><b>中断安全语义</b>：有空闲许可时通过无参 {@link Semaphore#tryAcquire()} 直接拿证并保留线程中断标记；
 *       仅在许可耗尽需进入有界等待且发生 {@link InterruptedException}（含已中断线程遇 0 空闲许可）时，
 *       立刻恢复当前线程中断标记，记录 {@code result=interrupted} 指标且绝不误释放未持有的许可，直接拒绝本次回源。</li>
 * </ol>
 */
@Component
public class RouteDbBacksourceLimiter {

    public static final String IN_FLIGHT_METRIC = "campaignlink.cache.db_backsource.in_flight";
    public static final String REQUESTS_METRIC = "campaignlink.cache.db_backsource.requests";
    public static final String RESULT_TAG = "result";

    private static final Logger log = LoggerFactory.getLogger(RouteDbBacksourceLimiter.class);
    private static final Permit NO_OP_PERMIT = () -> {
    };

    private final DbBacksourceLimiterProperties properties;
    private final Semaphore semaphore;
    private final long acquireTimeoutNanos;
    private final AtomicInteger inFlight = new AtomicInteger(0);

    private final Counter acquiredCounter;
    private final Counter rejectedCounter;
    private final Counter interruptedCounter;
    private final Counter bypassCounter;

    public RouteDbBacksourceLimiter(DbBacksourceLimiterProperties properties, MeterRegistry meterRegistry) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        // 非公平信号量（fair = false）：避免严格 FIFO 排队带来的额外线程挂起与上下文切换，最大化高并发跳转回源吞吐
        this.semaphore = new Semaphore(properties.maxConcurrent(), false);
        this.acquireTimeoutNanos = properties.acquireTimeout().toNanos();

        Gauge.builder(IN_FLIGHT_METRIC, this.inFlight, AtomicInteger::get)
                .description("Number of in-flight MySQL route backsource queries currently holding a limiter permit")
                .register(meterRegistry);

        this.acquiredCounter = registerRequestCounter(meterRegistry, "acquired");
        this.rejectedCounter = registerRequestCounter(meterRegistry, "rejected");
        this.interruptedCounter = registerRequestCounter(meterRegistry, "interrupted");
        this.bypassCounter = registerRequestCounter(meterRegistry, "bypass");
    }

    /**
     * 在 MySQL 回源并发限流保护下执行数据库查询。
     * <p>
     * 许可仅包裹 {@code loader} 执行期并在 {@code finally} 中立刻释放，避免将后续 Redis 写入或分布式锁释放纳入许可占用窗口；
     * 获取许可失败（超时/耗尽/被中断）时抛出 {@link RouteBacksourceOverloadedException} 触发受控 503 快速降级。
     */
    public <T> T execute(Supplier<T> loader) {
        return execute(null, loader);
    }

    /**
     * 在 MySQL 回源并发限流保护下执行指定短码的数据库查询。
     */
    public <T> T execute(String shortCode, Supplier<T> loader) {
        Objects.requireNonNull(loader, "loader must not be null");
        Permit permit = tryAcquire(shortCode)
                .orElseThrow(() -> new RouteBacksourceOverloadedException(shortCode, properties.retryAfterSeconds()));
        try (permit) {
            return loader.get();
        }
    }

    /**
     * 尝试获取一个 MySQL 回源并发许可。
     *
     * @return 获取成功或开关关闭旁路时返回幂等 {@link Permit}；超时耗尽或等待被中断时返回 {@link Optional#empty()}
     */
    public Optional<Permit> tryAcquire() {
        return tryAcquire(null);
    }

    /**
     * 尝试为指定短码获取一个 MySQL 回源并发许可。
     */
    public Optional<Permit> tryAcquire(String shortCode) {
        if (!properties.enabled()) {
            bypassCounter.increment();
            return Optional.of(NO_OP_PERMIT);
        }

        // 先走无参非阻塞 fast-path：无竞争热路径零等待直接拿证；
        // 同时允许已携带中断标记的线程（如分布式锁竞争退避被中断后兜底回源）在仍有空闲许可时直接获取许可，
        // 且原样保留 Thread.currentThread().isInterrupted() == true，避免 timed tryAcquire 在取证前先抛出 InterruptedException。
        boolean acquired = semaphore.tryAcquire();
        if (!acquired && acquireTimeoutNanos > 0L) {
            try {
                // 仅当全部许可被占满且配置了正向等待超时时才进入有界阻塞等待；
                // 若线程已中断或等待中被中断，立刻恢复中断标记并快速拒绝（503），不继续阻塞。
                acquired = semaphore.tryAcquire(acquireTimeoutNanos, TimeUnit.NANOSECONDS);
            } catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
                interruptedCounter.increment();
                log.warn(
                        "等待 MySQL 路由回源限流许可时线程被中断，快速拒绝本次回源: shortCode={}, inFlight={}, maxConcurrent={}, acquireTimeoutMs={}",
                        shortCode,
                        inFlight.get(),
                        properties.maxConcurrent(),
                        properties.acquireTimeout().toMillis()
                );
                return Optional.empty();
            }
        }

        if (!acquired) {
            rejectedCounter.increment();
            log.warn(
                    "MySQL 路由回源并发已达上限，快速拒绝本次回源: shortCode={}, inFlight={}, maxConcurrent={}, acquireTimeoutMs={}",
                    shortCode,
                    inFlight.get(),
                    properties.maxConcurrent(),
                    properties.acquireTimeout().toMillis()
            );
            return Optional.empty();
        }

        inFlight.incrementAndGet();
        acquiredCounter.increment();
        return Optional.of(new SemaphorePermit());
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    public int maxConcurrent() {
        return properties.maxConcurrent();
    }

    public int retryAfterSeconds() {
        return properties.retryAfterSeconds();
    }

    public int inFlight() {
        return inFlight.get();
    }

    public int availablePermits() {
        return semaphore.availablePermits();
    }

    private static Counter registerRequestCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(REQUESTS_METRIC)
                .description("Number of MySQL route backsource concurrency limiter requests grouped by result")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    /**
     * 已获取的回源并发许可句柄；{@link #close()} 幂等，可安全配合 try-with-resources 使用。
     */
    public interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    private final class SemaphorePermit implements Permit {
        private final AtomicBoolean released = new AtomicBoolean(false);

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                // 先递减在途计数再释放信号量，保证外部观测到的 inFlight 始终不超过 maxConcurrent
                inFlight.decrementAndGet();
                semaphore.release();
            }
        }
    }
}
