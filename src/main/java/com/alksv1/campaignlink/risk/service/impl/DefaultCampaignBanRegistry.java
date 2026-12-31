package com.alksv1.campaignlink.risk.service.impl;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.risk.config.RiskControlProperties;
import com.alksv1.campaignlink.risk.model.BanState;
import com.alksv1.campaignlink.risk.service.CampaignBanRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 默认双层风控封禁注册表实现：
 * <ol>
 *   <li>本机 {@link ConcurrentHashMap} 提供 O(1) 无锁封禁判定与单调 {@code banVersion} 守卫；</li>
 *   <li>Redis {@code cl:ban:campaign:{campaignId}} 使用单线程原子 Lua 脚本校验 {@code newVersion >= storedVersion}
 *       后再写入 JSON 载荷，防止并发/乱序事件把高版本解封或封禁状态回退为旧版本；</li>
 *   <li>所有 Redis 访问均接入 {@link RedisCircuitBreaker}，Redis 故障或熔断打开时严格 fail-open，依赖本机封禁态持续生效且不阻塞 302。</li>
 * </ol>
 */
@Service
public class DefaultCampaignBanRegistry implements CampaignBanRegistry {

    public static final String BAN_OPERATIONS_METRIC = "campaignlink.risk.ban.operations";
    public static final String STALE_VERSION_REJECTED_METRIC = "campaignlink.risk.ban.stale_version_rejected";
    public static final String REDIRECT_BLOCKED_METRIC = "campaignlink.risk.redirect.blocked";
    public static final String ACTIVE_BAN_COUNT_METRIC = "campaignlink.risk.ban.active.count";
    public static final String ACTION_TAG = "action";
    public static final String ACTION_BLOCK = "block";
    public static final String ACTION_UNBLOCK = "unblock";

    private static final String STATUS_BLOCKED = "BLOCKED";

    static final String MONOTONIC_UPSERT_LUA_SCRIPT = """
            local current = redis.call('GET', KEYS[1])
            local newVersion = tonumber(ARGV[1])
            local newBlocked = tonumber(ARGV[2])
            if current then
                local ok, decoded = pcall(cjson.decode, current)
                if ok and decoded and decoded.banVersion ~= nil then
                    local currentVersion = tonumber(decoded.banVersion)
                    if currentVersion ~= nil then
                        if newVersion < currentVersion then
                            return 0
                        end
                        if newVersion == currentVersion and decoded.blocked == true and newBlocked == 0 then
                            return 0
                        end
                    end
                end
            end
            redis.call('SET', KEYS[1], ARGV[3])
            return 1
            """;

    static final DefaultRedisScript<Long> MONOTONIC_UPSERT_SCRIPT = createMonotonicUpsertScript();

    private static final Logger log = LoggerFactory.getLogger(DefaultCampaignBanRegistry.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final RedisCircuitBreaker circuitBreaker;
    private final RiskControlProperties properties;
    private final Clock clock;

    private final ConcurrentHashMap<Long, BanState> localStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> shortCodeToCampaignId = new ConcurrentHashMap<>();
    private final Counter banBlockCounter;
    private final Counter banUnblockCounter;
    private final Counter staleVersionRejectedCounter;
    private final Counter redirectBlockedCounter;

    @Autowired
    public DefaultCampaignBanRegistry(
            StringRedisTemplate stringRedisTemplate,
            ObjectMapper objectMapper,
            RedisCircuitBreaker circuitBreaker,
            RiskControlProperties properties,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this.stringRedisTemplate = Objects.requireNonNull(stringRedisTemplate, "stringRedisTemplate must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");

        this.banBlockCounter = registerBanOperationCounter(meterRegistry, ACTION_BLOCK);
        this.banUnblockCounter = registerBanOperationCounter(meterRegistry, ACTION_UNBLOCK);
        this.staleVersionRejectedCounter = Counter.builder(STALE_VERSION_REJECTED_METRIC)
                .description("Number of stale ban_version updates rejected by monotonic version guard")
                .register(meterRegistry);
        this.redirectBlockedCounter = Counter.builder(REDIRECT_BLOCKED_METRIC)
                .description("Number of redirect requests blocked with 410 Gone by risk-control ban gate")
                .register(meterRegistry);
        Gauge.builder(ACTIVE_BAN_COUNT_METRIC, this, DefaultCampaignBanRegistry::activeBlockedCount)
                .description("Current number of locally tracked campaigns in active BLOCKED state")
                .register(meterRegistry);
    }

    @Override
    public boolean applyLocalState(BanState incoming) {
        if (incoming == null) {
            return false;
        }
        AtomicBoolean applied = new AtomicBoolean(false);
        localStates.compute(incoming.campaignId(), (campaignId, existing) -> {
            if (existing != null) {
                if (incoming.banVersion() < existing.banVersion()) {
                    staleVersionRejectedCounter.increment();
                    return existing;
                }
                if (incoming.banVersion() == existing.banVersion() && existing.blocked() && !incoming.blocked()) {
                    staleVersionRejectedCounter.increment();
                    return existing;
                }
            }
            applied.set(true);
            return incoming;
        });
        return applied.get();
    }

    @Override
    public boolean isBlockedLocally(long campaignId) {
        BanState state = localStates.get(campaignId);
        return state != null && state.blocked();
    }

    @Override
    public boolean isBlocked(long campaignId, String snapshotCampaignStatus, long snapshotBanVersion) {
        BanState local = localStates.get(campaignId);
        if (local != null) {
            if (local.blocked()) {
                return true;
            }
            if (snapshotBanVersion < local.banVersion()) {
                return false;
            }
        }
        return STATUS_BLOCKED.equals(snapshotCampaignStatus);
    }

    @Override
    public Optional<BanState> localState(long campaignId) {
        return Optional.ofNullable(localStates.get(campaignId));
    }

    @Override
    public long currentBanVersion(long campaignId) {
        BanState state = localStates.get(campaignId);
        return state != null ? state.banVersion() : 0L;
    }

    @Override
    public void recordBlock(long campaignId, long banVersion, String reason, Instant updatedAt) {
        banBlockCounter.increment();
        Instant effectiveUpdatedAt = updatedAt != null ? updatedAt : clock.instant();
        BanState state = new BanState(campaignId, true, banVersion, reason, effectiveUpdatedAt);
        // 先写本机封禁态，确保当前 JVM 在 0ms 内立即拦截所有后续请求
        applyLocalState(state);
        writeToRedis(state);
    }

    @Override
    public void recordUnblock(long campaignId, long banVersion, Instant updatedAt) {
        banUnblockCounter.increment();
        Instant effectiveUpdatedAt = updatedAt != null ? updatedAt : clock.instant();
        BanState state = new BanState(campaignId, false, banVersion, null, effectiveUpdatedAt);
        writeToRedis(state);
        applyLocalState(state);
    }

    @Override
    public Optional<BanState> refreshFromRedis(long campaignId) {
        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            log.debug("Redis 熔断器已打开，短路跳过共享封禁态读取，继续使用本机封禁态: campaignId={}", campaignId);
            return localState(campaignId);
        }

        String key = buildKey(campaignId);
        String payload;
        try {
            payload = stringRedisTemplate.opsForValue().get(key);
            circuitBreaker.onSuccess(permission);
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            log.warn("读取 Redis 风控封禁态失败，降级使用本机封禁态: campaignId={}, key={}", campaignId, key, exception);
            return localState(campaignId);
        }

        if (payload == null || payload.isBlank()) {
            return localState(campaignId);
        }

        try {
            BanState remote = objectMapper.readValue(payload, BanState.class);
            if (remote != null && remote.campaignId() == campaignId) {
                applyLocalState(remote);
            }
        } catch (RuntimeException exception) {
            log.warn("反序列化 Redis 风控封禁态失败，已忽略并继续使用本机封禁态: campaignId={}, key={}", campaignId, key, exception);
        }
        return localState(campaignId);
    }

    @Override
    public void observeSnapshot(long campaignId, String campaignStatus, long banVersion) {
        if (STATUS_BLOCKED.equals(campaignStatus)) {
            applyLocalState(new BanState(campaignId, true, banVersion, null, clock.instant()));
            return;
        }
        BanState existing = localStates.get(campaignId);
        if (existing != null && banVersion > existing.banVersion()) {
            applyLocalState(new BanState(campaignId, false, banVersion, null, clock.instant()));
        }
    }

    @Override
    public void syncBlockedCampaigns(Collection<Campaign> blockedCampaigns) {
        if (blockedCampaigns == null || blockedCampaigns.isEmpty()) {
            return;
        }
        for (Campaign campaign : blockedCampaigns) {
            if (campaign == null || campaign.getId() == null || !STATUS_BLOCKED.equals(campaign.getStatus())) {
                continue;
            }
            Instant updatedAt = campaign.getBlockedAt() != null
                    ? campaign.getBlockedAt().atZone(clock.getZone()).toInstant()
                    : clock.instant();
            BanState state = new BanState(
                    campaign.getId(),
                    true,
                    campaign.getBanVersion(),
                    campaign.getBlockReason(),
                    updatedAt
            );
            applyLocalState(state);
            writeToRedis(state);
        }
    }

    @Override
    public void registerBlockedShortCodes(long campaignId, Collection<String> shortCodes) {
        if (shortCodes == null || shortCodes.isEmpty()) {
            return;
        }
        for (String shortCode : shortCodes) {
            if (shortCode != null && !shortCode.isBlank()) {
                shortCodeToCampaignId.put(shortCode, campaignId);
            }
        }
    }

    @Override
    public void clearBlockedShortCodes(Collection<String> shortCodes) {
        if (shortCodes == null || shortCodes.isEmpty()) {
            return;
        }
        for (String shortCode : shortCodes) {
            if (shortCode != null && !shortCode.isBlank()) {
                shortCodeToCampaignId.remove(shortCode);
            }
        }
    }

    @Override
    public Optional<BanState> findBlockedStateByShortCode(String shortCode) {
        if (shortCode == null || shortCode.isBlank()) {
            return Optional.empty();
        }
        Long campaignId = shortCodeToCampaignId.get(shortCode);
        if (campaignId == null) {
            return Optional.empty();
        }
        BanState state = localStates.get(campaignId);
        if (state != null && state.blocked()) {
            return Optional.of(state);
        }
        shortCodeToCampaignId.remove(shortCode, campaignId);
        return Optional.empty();
    }

    @Override
    public void recordRedirectBlocked() {
        redirectBlockedCounter.increment();
    }

    @Override
    public int activeBlockedCount() {
        int count = 0;
        for (BanState state : localStates.values()) {
            if (state.blocked()) {
                count++;
            }
        }
        return count;
    }

    boolean writeToRedis(BanState state) {
        String key = buildKey(state.campaignId());
        String payload;
        try {
            payload = objectMapper.writeValueAsString(state);
        } catch (RuntimeException exception) {
            log.warn("序列化风控封禁态失败，已忽略 Redis 写入: campaignId={}, banVersion={}",
                    state.campaignId(), state.banVersion(), exception);
            return false;
        }

        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            log.debug("Redis 熔断器已打开，短路跳过风控封禁态写入，本机封禁态已生效: campaignId={}, banVersion={}",
                    state.campaignId(), state.banVersion());
            return false;
        }

        try {
            Long written = stringRedisTemplate.execute(
                    MONOTONIC_UPSERT_SCRIPT,
                    List.of(key),
                    String.valueOf(state.banVersion()),
                    state.blocked() ? "1" : "0",
                    payload
            );
            circuitBreaker.onSuccess(permission);
            if (written != null && written == 0L) {
                staleVersionRejectedCounter.increment();
                return false;
            }
            return true;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            log.warn(
                    "写入 Redis 风控封禁态失败，已忽略以保障本机封禁态与写接口响应: campaignId={}, key={}, banVersion={}",
                    state.campaignId(),
                    key,
                    state.banVersion(),
                    exception
            );
            return false;
        }
    }

    String buildKey(long campaignId) {
        return properties.redisKeyPrefix() + campaignId;
    }

    private static DefaultRedisScript<Long> createMonotonicUpsertScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(MONOTONIC_UPSERT_LUA_SCRIPT);
        script.setResultType(Long.class);
        return script;
    }

    private static Counter registerBanOperationCounter(MeterRegistry meterRegistry, String action) {
        return Counter.builder(BAN_OPERATIONS_METRIC)
                .description("Number of risk-control campaign block and unblock operations")
                .tag(ACTION_TAG, action)
                .register(meterRegistry);
    }
}
