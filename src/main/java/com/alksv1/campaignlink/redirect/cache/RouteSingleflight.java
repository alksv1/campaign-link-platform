package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * 单机 Singleflight 请求合并组件，用于抑制同一 JVM 内热点短码 L1 MISS 引发的并发缓存击穿风暴。
 * <p>
 * 核心并发协作机制：
 * <ol>
 *   <li>领跑者选举：通过 {@link ConcurrentHashMap#putIfAbsent(Object, Object)} 原子写入本轮回源对应的
 *       {@link CompletableFuture}，返回 {@code null} 的线程成为唯一领跑者（leader）执行回源，
 *       返回已有 Future 的并发线程成为跟随者（coalesced）挂起等待共享结果；</li>
 *   <li>先清理再唤醒：领跑者在 {@code finally} 中先执行双参 {@code inFlight.remove(shortCode, created)}
 *       精确移除自身条目，再调用 {@code complete} / {@code completeExceptionally} 唤醒跟随线程。
 *       这样做既杜绝了异常或正常结束后的 Map 内存泄漏，又借助 CompletableFuture 的 happens-before 语义
 *       保证跟随线程被唤醒时条目已清理完毕，后续新请求不会搭到已结束或已失败的旧 Future；</li>
 *   <li>跟随线程中断安全：跟随线程在 {@code existing.get()} 被中断时，仅恢复自身中断标记并抛异常返回，
 *       绝不调用 {@code existing.cancel(...)}，避免误取消领跑者或牵连其他等待同一 Future 的跟随线程；</li>
 *   <li>异常原样解包传播：领跑者与跟随者均按原类型向上传播 {@link RuntimeException} 与 {@link Error}
 *       （例如 404 对应的 {@code TrackingLinkNotFoundException} / {@code CampaignNotFoundException}），
 *       确保全局异常处理器对领跑请求与跟随请求返回完全一致的 HTTP 状态码与错误响应。</li>
 * </ol>
 */
@Component
public class RouteSingleflight {

    public static final String REQUESTS_METRIC = "campaignlink.cache.singleflight.requests";
    public static final String INFLIGHT_METRIC = "campaignlink.cache.singleflight.inflight";
    public static final String RESULT_TAG = "result";

    private final SingleflightProperties properties;
    private final ConcurrentHashMap<String, CompletableFuture<RouteSnapshot>> inFlight = new ConcurrentHashMap<>();
    private final Counter leaderCounter;
    private final Counter coalescedCounter;
    private final Counter bypassCounter;

    public RouteSingleflight(SingleflightProperties properties, MeterRegistry meterRegistry) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.leaderCounter = registerRequestCounter(meterRegistry, "leader");
        this.coalescedCounter = registerRequestCounter(meterRegistry, "coalesced");
        this.bypassCounter = registerRequestCounter(meterRegistry, "bypass");
        Gauge.builder(INFLIGHT_METRIC, this.inFlight, ConcurrentHashMap::size)
                .description("Number of distinct short codes currently in-flight in route singleflight")
                .register(meterRegistry);
    }

    /**
     * 按 {@code shortCode} 合并同一 JVM 内的并发回源调用。
     *
     * @param shortCode 短码 Key
     * @param loader    实际回源逻辑（L2 Redis -> MySQL）
     * @return 回源得到的路由快照
     */
    public RouteSnapshot execute(String shortCode, Supplier<RouteSnapshot> loader) {
        Objects.requireNonNull(loader, "loader must not be null");

        if (!properties.enabled()) {
            bypassCounter.increment();
            return loader.get();
        }
        // ConcurrentHashMap 不允许 null Key，空/空白短码直接透传回源，避免 NPE 且不污染 leader/coalesced 指标
        if (shortCode == null || shortCode.isBlank()) {
            return loader.get();
        }

        // 利用 putIfAbsent 的原子性选举唯一领跑者：返回 null 表示本线程胜出，非 null 表示已有同 Key 回源进行中
        CompletableFuture<RouteSnapshot> created = new CompletableFuture<>();
        CompletableFuture<RouteSnapshot> existing = inFlight.putIfAbsent(shortCode, created);
        if (existing == null) {
            leaderCounter.increment();
            return executeAsLeader(shortCode, loader, created);
        }

        coalescedCounter.increment();
        return awaitLeader(shortCode, existing);
    }

    /**
     * 领跑者执行实际回源，并在 {@code finally} 中严格按“先双参 remove、再 complete/completeExceptionally”的顺序收尾。
     */
    private RouteSnapshot executeAsLeader(
            String shortCode,
            Supplier<RouteSnapshot> loader,
            CompletableFuture<RouteSnapshot> created
    ) {
        RouteSnapshot result = null;
        Throwable failure = null;
        try {
            result = loader.get();
            return result;
        } catch (Throwable throwable) {
            failure = throwable;
            throw rethrowUnchecked(shortCode, throwable);
        } finally {
            // 先双参精确移除自身 Future，再唤醒全部跟随线程：
            // 1. 防止新到达的请求在短暂竞态窗口内搭到已经结束或失败的旧 Future；
            // 2. 确保成功、业务异常或 Error 任何路径下都不会在 inFlight 中残留条目。
            inFlight.remove(shortCode, created);
            if (failure != null) {
                created.completeExceptionally(failure);
            } else {
                created.complete(result);
            }
        }
    }

    /**
     * 跟随者等待领跑者完成共享 Future；中断时绝不 cancel 共享 Future，执行异常时原样解包底层异常抛出。
     */
    private RouteSnapshot awaitLeader(String shortCode, CompletableFuture<RouteSnapshot> existing) {
        try {
            return existing.get();
        } catch (InterruptedException interruptedException) {
            // 仅恢复当前线程的中断状态并退出，绝不调用 existing.cancel(...) 以免误杀领跑者或其他跟随者
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted while waiting for in-flight route load for shortCode: " + shortCode,
                    interruptedException
            );
        } catch (ExecutionException executionException) {
            // 解包 ExecutionException 中的真实 cause，保持业务异常（如 404）与 Error 原样传播
            throw rethrowUnchecked(shortCode, executionException.getCause());
        }
    }

    private static RuntimeException rethrowUnchecked(String shortCode, Throwable cause) {
        if (cause instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(
                "In-flight route load failed for shortCode: " + shortCode,
                cause
        );
    }

    private static Counter registerRequestCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(REQUESTS_METRIC)
                .description("Number of route singleflight requests grouped by execution role")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }
}
