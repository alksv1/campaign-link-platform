package com.alksv1.campaignlink.shortlink.redirect.cache;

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

@Component
public class RouteBloomFilter {

    public static final String REQUESTS_METRIC = "redirect.cache.bloom.requests";
    public static final String WRITE_FAILED_METRIC = "redirect.cache.bloom.write.failed";
    public static final String RESULT_TAG = "result";

    static final long MIN_BIT_SIZE = 64L;
    static final long MAX_BIT_SIZE = Integer.MAX_VALUE;
    static final int ADD_BATCH_MAX_OFFSETS = 2000;
    static final String READY_SENTINEL_SUFFIX = ":ready";
    static final long RESULT_NOT_READY = -1L;

    private static final long GOLDEN_RATIO_GAMMA = 0x9e3779b97f4a7c15L;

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
    private static final ThreadLocal<MessageDigest> SHA_256 = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm not available", exception);
        }
    });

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

    public boolean mightContain(String shortCode) {
        if (!properties.enabled()) {
            bypassCounter.increment();
            return true;
        }
        if (shortCode == null || shortCode.isBlank()) {
            return true;
        }
        if (!ready.get()) {
            notReadyCounter.increment();
            return true;
        }
        if (!circuitBreaker.tryAcquirePermission()) {
            circuitOpenCounter.increment();
            log.debug("Redis circuit breaker is open; fail-open bypassing Bloom check: shortCode={}", shortCode);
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
            circuitBreaker.onSuccess();
            if (Long.valueOf(RESULT_NOT_READY).equals(result)) {
                if (ready.compareAndSet(true, false)) {
                    log.warn(
                            "Redis Bloom bitmap or ready sentinel missing; degrading to not_ready (fail-open): key={}, sentinelKey={}, shortCode={}",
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
            log.warn("Unexpected Redis Bloom check result; fail-open: shortCode={}, key={}, result={}", shortCode, properties.key(), result);
            return true;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            errorCounter.increment();
            log.warn("Redis Bloom check failed; fail-open: shortCode={}, key={}", shortCode, properties.key(), exception);
            return true;
        }
    }

    public boolean add(String shortCode) {
        if (!properties.enabled() || shortCode == null || shortCode.isBlank()) {
            return true;
        }
        if (!circuitBreaker.tryAcquirePermission()) {
            writeFailedCounter.increment();
            markDirty();
            log.debug("Redis circuit breaker is open; skipping Bloom add and marking dirty: shortCode={}, key={}", shortCode, properties.key());
            return false;
        }
        long[] offsets = computeBitOffsets(shortCode);
        Object[] args = toStringArgs(offsets);
        try {
            writeBits(args);
            circuitBreaker.onSuccess();
            return true;
        } catch (RuntimeException exception) {
            markDirty();
            circuitBreaker.onFailure(exception);
            writeFailedCounter.increment();
            invalidateSharedReadiness();
            log.warn("Failed to add shortCode to Redis Bloom filter; marking dirty (fail-open): shortCode={}, key={}", shortCode, properties.key(), exception);
            return false;
        }
    }

    private void writeBits(Object[] args) {
        Long result = stringRedisTemplate.execute(ADD_BITS_SCRIPT, writeKeys, args);
        if (Long.valueOf(RESULT_NOT_READY).equals(result)) {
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
        if (!circuitBreaker.tryAcquirePermission()) {
            return;
        }
        try {
            stringRedisTemplate.delete(List.of(readySentinelKey, generationKey));
            circuitBreaker.onSuccess();
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            log.warn("Failed to invalidate shared Bloom readiness keys: key={}", properties.key(), exception);
        }
    }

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

    synchronized boolean beginWarmup() {
        warmupToken = null;
        if (!properties.enabled()) {
            return false;
        }
        if (!circuitBreaker.tryAcquirePermission()) {
            return false;
        }
        try {
            warmupToken = stringRedisTemplate.execute(
                    BEGIN_WARMUP_SCRIPT,
                    writeKeys,
                    dirty ? "dirty" : "clean",
                    UUID.randomUUID().toString()
            );
            circuitBreaker.onSuccess();
            return warmupToken != null;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            log.warn("Failed to verify Redis connectivity for Bloom warmup; staying fail-open: key={}", properties.key(), exception);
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

    synchronized boolean markReady() {
        String token = warmupToken;
        warmupToken = null;
        if (token == null) {
            return false;
        }
        if (!circuitBreaker.tryAcquirePermission()) {
            ready.set(false);
            log.warn("Redis circuit breaker is open; cannot publish Bloom ready sentinel: key={}", properties.key());
            return false;
        }
        try {
            Long published = stringRedisTemplate.execute(MARK_READY_SCRIPT, writeKeys, token);
            circuitBreaker.onSuccess();
            if (!Long.valueOf(1L).equals(published)) {
                ready.set(false);
                return false;
            }
            dirty = false;
            ready.set(true);
            return true;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            ready.set(false);
            log.warn("Failed to publish Redis Bloom ready sentinel; staying fail-open: key={}", properties.key(), exception);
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
        if (!circuitBreaker.tryAcquirePermission()) {
            writeFailedCounter.increment();
            ready.set(false);
            log.debug("Redis circuit breaker is open; skipping batch Bloom add: batchOffsets={}, sampleShortCode={}", offsetBatch.size(), sampleShortCode);
            return false;
        }
        Object[] args = offsetBatch.toArray(Object[]::new);
        try {
            writeBits(args);
            circuitBreaker.onSuccess();
            return true;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            writeFailedCounter.increment();
            ready.set(false);
            log.warn("Batch Redis Bloom add failed; degrading to not_ready: batchOffsets={}, sampleShortCode={}", offsetBatch.size(), sampleShortCode, exception);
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
        MessageDigest digest = SHA_256.get();
        digest.reset();
        return digest.digest(value.getBytes(StandardCharsets.UTF_8));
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
