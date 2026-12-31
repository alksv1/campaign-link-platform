package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于原生 Redis BitMap + Lua 脚本的短码路由布隆过滤器（零额外依赖，纯 {@link StringRedisTemplate} 实现）。
 * <p>
 * 核心架构设计说明：
 * <ol>
 *   <li><b>1 次 RTT + 多实例共享一致性</b>：所有应用实例共用同一个 Redis BitMap Key 与伴生就绪哨兵键
 *       （{@code <key>:ready}），写入端通过 {@code ADD_BITS_SCRIPT} 在单次 {@code EVAL} 中批量执行 {@code SETBIT}
 *       （永不写入就绪哨兵键），查询端通过 {@code CHECK_BITS_SCRIPT} 在单次 {@code EVAL} 中原子校验位图与就绪哨兵键
 *       （缺失立即返回 {@code -1}）并完成全部 {@code k} 个位偏移的 {@code GETBIT} 检查（遇 0 立即短路返回 0），
 *       无需引入 Redisson 或 RedisBloom 模块即可在标准 {@code redis:7.4-alpine} 上运行；</li>
 *   <li><b>标准参数推导与 SHA-256 双重哈希</b>：根据预期元素数 {@code n} 与目标误判率 {@code p} 自动计算位数组大小
 *       {@code m = ceil(-n * ln(p) / (ln 2)^2)}（封顶 {@link Integer#MAX_VALUE} 约 256MB，安全落在 Redis 512MB
 *       String 限制之内）和哈希函数个数 {@code k = round((m / n) * ln 2)}；通过 SHA-256 摘要前 16 字节拆分
 *       64 位 {@code h1}、{@code h2}，按双重哈希公式 {@code h_i(x) = (h1 + i * h2) mod m}（使用无符号余数避免
 *       {@code Math.abs(Long.MIN_VALUE)} 溢出）派生 {@code k} 个确定性位偏移；</li>
 *   <li><b>只存在假阳性、绝不允许假阴性（Zero False Negatives）</b>：若某位为 0 则短码一定不存在，可直接返回
 *       404 阻断缓存穿透；若全部位为 1 则短码“可能存在”，继续走 Singleflight / L2 / 分布式锁 / MySQL 核验。
 *       标准布隆过滤器不支持删除操作——处于 DISABLED/PAUSED 等非活跃状态（返回 410）的真实短链仍保留在过滤器中，
 *       放行后由下游路由快照状态校验精准返回 410；</li>
 *   <li><b>严格 fail-open 兜底</b>：当功能开关关闭、启动预热尚未完成（{@code ready == false}）、Redis 重启/清空或
 *       未预热导致就绪哨兵键缺失（{@code CHECK_BITS_SCRIPT} 返回 {@code -1}，自动将 {@code ready} 翻转为 {@code false}）、
 *       Redis 写入失败导致位图可能缺失新短码（自动将 {@code ready} 置为 {@code false} 防静默假阴性）或查询发生任何 Redis
 *       异常时，{@link #mightContain(String)} 一律返回 {@code true} 放行至下游链路，绝不因过滤器故障误杀真实有效短链。</li>
 * </ol>
 */
@Component
public class RouteBloomFilter {

    public static final String REQUESTS_METRIC = "campaignlink.cache.bloom.requests";
    public static final String WRITE_FAILED_METRIC = "campaignlink.cache.bloom.write.failed";
    public static final String RESULT_TAG = "result";

    static final long MIN_BIT_SIZE = 64L;
    static final long MAX_BIT_SIZE = Integer.MAX_VALUE;
    static final int ADD_BATCH_MAX_OFFSETS = 2000;
    static final String READY_SENTINEL_SUFFIX = ":ready";
    static final long RESULT_NOT_READY = -1L;

    private static final long GOLDEN_RATIO_GAMMA = 0x9e3779b97f4a7c15L;

    // 同一轮并发预热共用一个令牌。删除令牌可阻止任何实例发布失效前开始的扫描结果。
    static final DefaultRedisScript<String> BEGIN_WARMUP_SCRIPT = new DefaultRedisScript<>("""
            if ARGV[1] == 'dirty' or redis.call('EXISTS', KEYS[1]) == 0 then
                redis.call('DEL', KEYS[2], KEYS[3])
            end
            redis.call('SET', KEYS[1], '', 'NX')
            redis.call('SET', KEYS[3], ARGV[2], 'NX')
            return redis.call('GET', KEYS[3])
            """, String.class);

    static final DefaultRedisScript<Long> MARK_READY_SCRIPT = createLongScript("""
            if redis.call('GET', KEYS[3]) ~= ARGV[1] or redis.call('EXISTS', KEYS[1]) == 0 then
                return 0
            end
            redis.call('SET', KEYS[2], '1')
            return 1
            """);

    static final String ADD_BITS_LUA_SCRIPT = """
            local missing = redis.call('EXISTS', KEYS[1]) == 0
            if missing then
                redis.call('DEL', KEYS[2], KEYS[3])
            end
            for i = 1, #ARGV do
                redis.call('SETBIT', KEYS[1], tonumber(ARGV[i]), 1)
            end
            if missing then
                return -1
            end
            return 1
            """;

    static final String CHECK_BITS_LUA_SCRIPT = """
            if redis.call('GET', KEYS[2]) ~= '1' or redis.call('EXISTS', KEYS[1]) == 0 then
                return -1
            end
            for i = 1, #ARGV do
                if redis.call('GETBIT', KEYS[1], tonumber(ARGV[i])) == 0 then
                    return 0
                end
            end
            return 1
            """;

    static final DefaultRedisScript<Long> ADD_BITS_SCRIPT = createLongScript(ADD_BITS_LUA_SCRIPT);
    static final DefaultRedisScript<Long> CHECK_BITS_SCRIPT = createLongScript(CHECK_BITS_LUA_SCRIPT);

    private static final Logger log = LoggerFactory.getLogger(RouteBloomFilter.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final BloomFilterProperties properties;
    private final RedisCircuitBreaker circuitBreaker;
    private final String readySentinelKey;
    private final String generationKey;
    private final List<String> writeKeys;
    private final long bitSize;
    private final int hashFunctions;
    private final AtomicBoolean ready;
    private volatile boolean dirty;
    private String warmupToken;

    private final Counter passedCounter;
    private final Counter rejectedCounter;
    private final Counter bypassCounter;
    private final Counter notReadyCounter;
    private final Counter circuitOpenCounter;
    private final Counter errorCounter;
    private final Counter writeFailedCounter;

    public RouteBloomFilter(
            StringRedisTemplate stringRedisTemplate,
            BloomFilterProperties properties,
            RedisCircuitBreaker circuitBreaker,
            MeterRegistry meterRegistry
    ) {
        this.stringRedisTemplate = Objects.requireNonNull(stringRedisTemplate, "stringRedisTemplate must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.readySentinelKey = properties.key() + READY_SENTINEL_SUFFIX;
        this.generationKey = properties.key() + ":generation";
        this.writeKeys = List.of(properties.key(), readySentinelKey, generationKey);
        this.bitSize = optimalBitSize(properties.expectedInsertions(), properties.fpp());
        this.hashFunctions = optimalHashFunctions(properties.expectedInsertions(), this.bitSize);
        // warmupOnStartup=false 时允许首次 Lua 查询原子校验 KEYS[2] 哨兵键；若哨兵键缺失将返回 -1 并自动翻转为 false（fail-open）
        this.ready = new AtomicBoolean(!properties.warmupOnStartup());

        this.passedCounter = registerRequestCounter(meterRegistry, "passed");
        this.rejectedCounter = registerRequestCounter(meterRegistry, "rejected");
        this.bypassCounter = registerRequestCounter(meterRegistry, "bypass");
        this.notReadyCounter = registerRequestCounter(meterRegistry, "not_ready");
        this.circuitOpenCounter = registerRequestCounter(meterRegistry, "circuit_open");
        this.errorCounter = registerRequestCounter(meterRegistry, "error");
        this.writeFailedCounter = Counter.builder(WRITE_FAILED_METRIC)
                .description("Number of failed Redis BitMap Bloom filter write attempts")
                .register(meterRegistry);
    }

    /**
     * 判断指定短码是否可能存在于系统中。
     *
     * @param shortCode 待查询短码
     * @return {@code false} 表示短码一定不存在，调用方可直接返回 404；
     *         {@code true} 表示短码可能存在或处于 fail-open 放行状态，需继续查询下游缓存/数据库
     */
    public boolean mightContain(String shortCode) {
        if (!properties.enabled()) {
            bypassCounter.increment();
            return true;
        }
        // 非法空白短码直接放行由下游统一处理，不触碰 Redis 也不污染过滤器指标
        if (shortCode == null || shortCode.isBlank()) {
            return true;
        }
        if (!ready.get()) {
            notReadyCounter.increment();
            return true;
        }
        // Redis 熔断打开时严格 fail-open 放行，确保零假阴性且不等待超时
        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            circuitOpenCounter.increment();
            log.debug("Redis 熔断器已打开，短路跳过 Redis 布隆过滤器查询并 fail-open 放行: shortCode={}", shortCode);
            return true;
        }

        long[] offsets = computeBitOffsets(shortCode);
        Object[] args = toStringArgs(offsets);
        try {
            Long result = stringRedisTemplate.execute(
                    CHECK_BITS_SCRIPT,
                    List.of(properties.key(), readySentinelKey),
                    args
            );
            // 无论位图命中（1）、判定不存在（0）还是就绪哨兵缺失（-1），均代表 Redis 正常响应，记录熔断器成功
            circuitBreaker.onSuccess(permission);
            if (Long.valueOf(RESULT_NOT_READY).equals(result)) {
                if (ready.compareAndSet(true, false)) {
                    log.warn(
                            "Redis 布隆过滤器位图或就绪哨兵键缺失，已降级为 not_ready 并 fail-open 放行: key={}, sentinelKey={}, shortCode={}",
                            properties.key(),
                            readySentinelKey,
                            shortCode
                    );
                }
                notReadyCounter.increment();
                return true;
            }
            if (Long.valueOf(0L).equals(result)) {
                rejectedCounter.increment();
                return false;
            }
            if (Long.valueOf(1L).equals(result)) {
                passedCounter.increment();
                return true;
            }
            errorCounter.increment();
            log.warn(
                    "查询 Redis 布隆过滤器返回异常结果，已 fail-open 放行: shortCode={}, key={}, sentinelKey={}, result={}",
                    shortCode,
                    properties.key(),
                    readySentinelKey,
                    result
            );
            return true;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            errorCounter.increment();
            log.warn(
                    "查询 Redis 布隆过滤器失败，已 fail-open 放行回源下游链路: shortCode={}, key={}, sentinelKey={}",
                    shortCode,
                    properties.key(),
                    readySentinelKey,
                    exception
            );
            return true;
        }
    }

    /**
     * 将单个新建短码写入 Redis BitMap 布隆过滤器（单次 Lua RTT 设置全部 {@code k} 个位）。
     * <p>
     * 若熔断器已打开或写入期间 Redis 发生异常，除记录指标外，会主动将 {@code ready} 置为 {@code false}（fail-open），
     * 防止 Redis 恢复后对该新建短码产生假阴性误判（404）。
     *
     * @param shortCode 新建短码
     * @return {@code true} 表示写入成功（或开关关闭/输入为空）；{@code false} 表示被熔断短路或发生 Redis 写入失败
     */
    public boolean add(String shortCode) {
        if (!properties.enabled() || shortCode == null || shortCode.isBlank()) {
            return true;
        }
        // 熔断打开时不得静默跳过而不置位 ready=false，否则 Redis 恢复后该新短码将遭遇假阴性 404
        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            writeFailedCounter.increment();
            markDirty();
            log.debug(
                    "Redis 熔断器已打开，短路跳过写入 Redis 布隆过滤器并降级为 not_ready（fail-open）: shortCode={}, key={}",
                    shortCode,
                    properties.key()
            );
            return false;
        }
        long[] offsets = computeBitOffsets(shortCode);
        Object[] args = toStringArgs(offsets);
        try {
            writeBits(args);
            circuitBreaker.onSuccess(permission);
            return true;
        } catch (RuntimeException exception) {
            markDirty();
            invalidateSharedReadiness();
            circuitBreaker.onFailure(permission);
            writeFailedCounter.increment();
            log.warn(
                    "写入 Redis 布隆过滤器失败，已降级为 not_ready（fail-open）以避免新短码出现假阴性: shortCode={}, key={}",
                    shortCode,
                    properties.key(),
                    exception
            );
            return false;
        }
    }

    private void writeBits(Object[] args) {
        Long result = stringRedisTemplate.execute(ADD_BITS_SCRIPT, writeKeys, args);
        if (Long.valueOf(RESULT_NOT_READY).equals(result)) {
            // 本次置位成功，但只重建了局部位图，须重新预热。
            markNotReady();
        } else if (!Long.valueOf(1L).equals(result)) {
            throw new IllegalStateException("Redis did not confirm Bloom bitmap write");
        }
    }

    private synchronized void markDirty() {
        ready.set(false);
        dirty = true;
        warmupToken = null;
    }

    private void invalidateSharedReadiness() {
        try {
            stringRedisTemplate.delete(List.of(readySentinelKey, generationKey));
        } catch (RuntimeException exception) {
            log.warn("Redis 布隆过滤器失效通知失败，将在恢复预热前重试: key={}", properties.key(), exception);
        }
    }

    /**
     * 批量将多个短码写入 Redis BitMap 布隆过滤器（用于预热）。
     * <p>
     * 自动过滤空值并去重，将位偏移展平后按每批最多 {@value #ADD_BATCH_MAX_OFFSETS} 个位偏移分块执行单次 Lua
     * {@code EVAL}，大幅减少启动预热网络往返次数；任一分块写入失败时记录指标、置位 {@code ready = false} 并返回
     * {@code false}，绝不向上抛异常。
     *
     * @param shortCodes 待写入短码集合
     * @return {@code true} 表示全部写入成功（或开关关闭/输入为空）；{@code false} 表示发生 Redis 写入失败
     */
    public boolean addAll(Collection<String> shortCodes) {
        if (!properties.enabled() || shortCodes == null || shortCodes.isEmpty()) {
            return true;
        }

        List<String> validCodes = shortCodes.stream()
                .filter(code -> code != null && !code.isBlank())
                .distinct()
                .toList();
        if (validCodes.isEmpty()) {
            return true;
        }

        List<String> offsetBatch = new ArrayList<>(Math.min(ADD_BATCH_MAX_OFFSETS, validCodes.size() * hashFunctions));
        for (String shortCode : validCodes) {
            long[] offsets = computeBitOffsets(shortCode);
            for (long offset : offsets) {
                offsetBatch.add(Long.toString(offset));
                if (offsetBatch.size() >= ADD_BATCH_MAX_OFFSETS) {
                    if (!executeAddBatch(offsetBatch, shortCode)) {
                        return false;
                    }
                    offsetBatch.clear();
                }
            }
        }
        if (!offsetBatch.isEmpty()) {
            return executeAddBatch(offsetBatch, validCodes.getLast());
        }
        return true;
    }

    boolean isDirty() {
        return dirty;
    }

    // 扫描前先确认 Redis 可用。SET NX 创建零长度位图，使空库也能正常拦截，且不会覆盖并发写入。
    synchronized boolean beginWarmup() {
        warmupToken = null;
        if (!properties.enabled()) {
            return false;
        }
        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            return false;
        }
        try {
            warmupToken = stringRedisTemplate.execute(BEGIN_WARMUP_SCRIPT, writeKeys,
                    dirty ? "dirty" : "clean", UUID.randomUUID().toString());
            circuitBreaker.onSuccess(permission);
            return warmupToken != null;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            log.warn(
                    "校验 Redis 布隆过滤器连通性失败，保持 fail-open（not_ready）状态: key={}",
                    properties.key(),
                    exception
            );
            return false;
        }
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    public boolean isReady() {
        return ready.get();
    }

    public String readySentinelKey() {
        return readySentinelKey;
    }

    // 与本地写失败互斥；跨实例通过 Lua 校验同一代位图后才发布就绪状态。
    synchronized boolean markReady() {
        String token = warmupToken;
        warmupToken = null;
        if (token == null) {
            return false;
        }
        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            ready.set(false);
            log.warn(
                    "Redis 熔断器已打开，无法写入 Redis 布隆过滤器就绪哨兵键，保持 fail-open（not_ready）状态: key={}, sentinelKey={}",
                    properties.key(),
                    readySentinelKey
            );
            return false;
        }
        try {
            Long published = stringRedisTemplate.execute(MARK_READY_SCRIPT, writeKeys, token);
            circuitBreaker.onSuccess(permission);
            if (!Long.valueOf(1L).equals(published)) {
                ready.set(false);
                return false;
            }
            dirty = false;
            ready.set(true);
            return true;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            ready.set(false);
            log.warn(
                    "写入 Redis 布隆过滤器就绪哨兵键失败，保持 fail-open（not_ready）状态: key={}, sentinelKey={}",
                    properties.key(),
                    readySentinelKey,
                    exception
            );
            return false;
        }
    }

    public void markNotReady() {
        ready.set(false);
    }

    public long bitSize() {
        return bitSize;
    }

    public int hashFunctions() {
        return hashFunctions;
    }

    /**
     * 使用 SHA-256 双重哈希计算短码对应的 {@code k} 个位偏移：{@code h_i(x) = (h1 + i * h2) mod m}。
     */
    long[] computeBitOffsets(String shortCode) {
        byte[] digest = sha256(shortCode);
        long h1 = bytesToLong(digest, 0);
        long h2 = bytesToLong(digest, 8);
        if (h2 == 0L) {
            h2 = GOLDEN_RATIO_GAMMA;
        }

        long[] offsets = new long[hashFunctions];
        for (int i = 0; i < hashFunctions; i++) {
            long combined = h1 + (long) i * h2;
            offsets[i] = Long.remainderUnsigned(combined, bitSize);
        }
        return offsets;
    }

    static long optimalBitSize(long expectedInsertions, double fpp) {
        double rawBits = (-expectedInsertions * Math.log(fpp)) / (Math.log(2.0) * Math.log(2.0));
        if (!Double.isFinite(rawBits) || rawBits >= MAX_BIT_SIZE) {
            return MAX_BIT_SIZE;
        }
        return Math.max(MIN_BIT_SIZE, (long) Math.ceil(rawBits));
    }

    static int optimalHashFunctions(long expectedInsertions, long bitSize) {
        long rounded = Math.round(((double) bitSize / expectedInsertions) * Math.log(2.0));
        return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, rounded));
    }

    private boolean executeAddBatch(List<String> offsetBatch, String sampleShortCode) {
        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            writeFailedCounter.increment();
            ready.set(false);
            log.debug(
                    "Redis 熔断器已打开，短路跳过批量写入 Redis 布隆过滤器并降级为 not_ready（fail-open）: batchOffsets={}, sampleShortCode={}, key={}",
                    offsetBatch.size(),
                    sampleShortCode,
                    properties.key()
            );
            return false;
        }
        Object[] args = offsetBatch.toArray(Object[]::new);
        try {
            writeBits(args);
            circuitBreaker.onSuccess(permission);
            return true;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            writeFailedCounter.increment();
            ready.set(false);
            log.warn(
                    "批量写入 Redis 布隆过滤器失败，已降级为 not_ready（fail-open）: batchOffsets={}, sampleShortCode={}, key={}",
                    offsetBatch.size(),
                    sampleShortCode,
                    properties.key(),
                    exception
            );
            return false;
        }
    }

    private static Object[] toStringArgs(long[] offsets) {
        Object[] args = new Object[offsets.length];
        for (int i = 0; i < offsets.length; i++) {
            args[i] = Long.toString(offsets[i]);
        }
        return args;
    }

    private static byte[] sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm not available", exception);
        }
    }

    private static long bytesToLong(byte[] bytes, int offset) {
        return ((long) (bytes[offset] & 0xFF) << 56)
                | ((long) (bytes[offset + 1] & 0xFF) << 48)
                | ((long) (bytes[offset + 2] & 0xFF) << 40)
                | ((long) (bytes[offset + 3] & 0xFF) << 32)
                | ((long) (bytes[offset + 4] & 0xFF) << 24)
                | ((long) (bytes[offset + 5] & 0xFF) << 16)
                | ((long) (bytes[offset + 6] & 0xFF) << 8)
                | ((long) (bytes[offset + 7] & 0xFF));
    }

    private static DefaultRedisScript<Long> createLongScript(String scriptText) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(scriptText);
        script.setResultType(Long.class);
        return script;
    }

    private static Counter registerRequestCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(REQUESTS_METRIC)
                .description("Number of Redis BitMap Bloom filter lookup attempts")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }
}
