package com.alksv1.campaignlink.hotkey.service.impl;

import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.model.HotkeyState;
import com.alksv1.campaignlink.hotkey.model.HotkeyStatus;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 基于滞回双阈值（{@code T_up / T_down}）+ 最小保持窗口 + 冷却观察窗口的热点 L1 晋升管理器。
 *
 * <p>核心并发模型：
 * <ol>
 *   <li><b>写端串行化</b>：{@link #reconcile(List)} 由单一后台探测线程调用（并以私有锁保证直接单测调用的可见性）；</li>
 *   <li><b>读端 100% 无锁</b>：每次对账后原子发布不可变 {@code volatile} {@link PromotionSnapshot}，
 *       302 热路径 {@link #isHot(String)} 仅为一次 {@code volatile} 读 + 不可变 {@code Set.contains}；</li>
 *   <li><b>内存严格有界</b>：退出冷却期回到 {@link HotkeyState#COLD} 的键立即从追踪表移除，
 *       受追踪条目数量受限于 Top-K 规模与有限冷却窗口，绝不随历史短码总数增长。</li>
 * </ol></p>
 */
@Service
public class DefaultHotkeyPromotionManager implements HotkeyPromotionManager {

    public static final String ACTIVE_COUNT_METRIC = "campaignlink.hotkey.active.count";
    public static final String COOLING_COUNT_METRIC = "campaignlink.hotkey.cooling.count";
    public static final String TRANSITIONS_METRIC = "campaignlink.hotkey.transitions";
    public static final String L1_PROMOTIONS_METRIC = "campaignlink.hotkey.l1.promotions";
    public static final String FROM_TAG = "from";
    public static final String TO_TAG = "to";
    public static final int MAX_VERSIONS_PER_STATE = 100_000;

    private static final Logger log = LoggerFactory.getLogger(DefaultHotkeyPromotionManager.class);
    private static final Comparator<HotkeyStatus> STATUS_COMPARATOR =
            Comparator.comparingLong(HotkeyStatus::estimatedCount).reversed()
                    .thenComparing(HotkeyStatus::shortCode);

    private final HotkeyProperties properties;
    private final Clock clock;

    private final Counter coldToHotCounter;
    private final Counter hotToCoolingCounter;
    private final Counter coolingToHotCounter;
    private final Counter coolingToColdCounter;
    private final Counter l1PromotionsCounter;

    private final Object reconcileLock = new Object();
    private final Map<String, HotkeyStatus> tracked = new HashMap<>();
    // 同一短码只在一张表中。按最近更新顺序分别限容，避免解封标记挤掉仍在生效的抑制。
    private final LinkedHashMap<String, Long> suppressedVersions = new LinkedHashMap<>();
    private final LinkedHashMap<String, Long> unblockedVersions = new LinkedHashMap<>();
    private volatile PromotionSnapshot snapshot = PromotionSnapshot.EMPTY;

    @Autowired
    public DefaultHotkeyPromotionManager(
            HotkeyProperties properties,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");

        this.coldToHotCounter = registerTransitionCounter(meterRegistry, HotkeyState.COLD, HotkeyState.HOT_L1);
        this.hotToCoolingCounter = registerTransitionCounter(meterRegistry, HotkeyState.HOT_L1, HotkeyState.COOLING);
        this.coolingToHotCounter = registerTransitionCounter(meterRegistry, HotkeyState.COOLING, HotkeyState.HOT_L1);
        this.coolingToColdCounter = registerTransitionCounter(meterRegistry, HotkeyState.COOLING, HotkeyState.COLD);
        this.l1PromotionsCounter = Counter.builder(L1_PROMOTIONS_METRIC)
                .description("Number of L1 route cache writes or refreshes promoted with extended hot-key logical TTL")
                .register(meterRegistry);

        Gauge.builder(ACTIVE_COUNT_METRIC, this, manager -> manager.snapshot.activeHotCount())
                .description("Current number of short codes in HOT_L1 promoted state")
                .register(meterRegistry);
        Gauge.builder(COOLING_COUNT_METRIC, this, manager -> manager.snapshot.coolingCount())
                .description("Current number of short codes in COOLING state awaiting demotion to COLD")
                .register(meterRegistry);
    }

    @Override
    public void reconcile(List<HotkeyEntry> topKSnapshot) {
        synchronized (reconcileLock) {
            if (!properties.enabled() || !properties.promotionEnabled()) {
                if (!tracked.isEmpty() || snapshot != PromotionSnapshot.EMPTY) {
                    tracked.clear();
                    snapshot = PromotionSnapshot.EMPTY;
                }
                return;
            }

            Instant now = clock.instant();
            long promoteThreshold = properties.promoteThreshold();
            long demoteThreshold = properties.demoteThreshold();
            Duration minHoldDuration = properties.minHoldDuration();
            Duration coolingDuration = properties.coolingDuration();

            List<HotkeyEntry> entries = topKSnapshot == null ? List.of() : topKSnapshot;
            Map<String, Long> topKCounts = HashMap.newHashMap(entries.size());
            for (HotkeyEntry entry : entries) {
                if (entry != null) {
                    topKCounts.put(entry.key(), entry.estimatedCount());
                }
            }

            // 第一遍：推进所有已在追踪表中的 HOT_L1 / COOLING 短码（单次对账内最多执行一次状态跃迁）
            Iterator<Map.Entry<String, HotkeyStatus>> iterator = tracked.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, HotkeyStatus> mapEntry = iterator.next();
                String shortCode = mapEntry.getKey();
                if (suppressedVersions.containsKey(shortCode)) {
                    iterator.remove();
                    continue;
                }
                HotkeyStatus current = mapEntry.getValue();
                long currentCount = topKCounts.getOrDefault(shortCode, 0L);

                if (current.state() == HotkeyState.HOT_L1) {
                    if (currentCount <= demoteThreshold
                            && hasElapsed(current.promotedAt(), now, minHoldDuration)) {
                        HotkeyStatus cooling = new HotkeyStatus(
                                shortCode,
                                currentCount,
                                HotkeyState.COOLING,
                                current.promotedAt(),
                                now,
                                now
                        );
                        mapEntry.setValue(cooling);
                        hotToCoolingCounter.increment();
                        log.info(
                                "热点短码进入冷却观察态: shortCode={}, estimatedCount={}, demoteThreshold={}, coolingDuration={}",
                                shortCode,
                                currentCount,
                                demoteThreshold,
                                coolingDuration
                        );
                    } else {
                        mapEntry.setValue(new HotkeyStatus(
                                shortCode,
                                currentCount,
                                HotkeyState.HOT_L1,
                                current.promotedAt(),
                                null,
                                now
                        ));
                    }
                } else if (current.state() == HotkeyState.COOLING) {
                    if (currentCount >= promoteThreshold) {
                        HotkeyStatus rePromoted = new HotkeyStatus(
                                shortCode,
                                currentCount,
                                HotkeyState.HOT_L1,
                                now,
                                null,
                                now
                        );
                        mapEntry.setValue(rePromoted);
                        coolingToHotCounter.increment();
                        log.info(
                                "冷却期热点短码流量反弹并重新晋升至 L1 延长缓存: shortCode={}, estimatedCount={}, promoteThreshold={}",
                                shortCode,
                                currentCount,
                                promoteThreshold
                        );
                    } else if (hasElapsed(current.coolingStartedAt(), now, coolingDuration)) {
                        iterator.remove();
                        coolingToColdCounter.increment();
                        log.info(
                                "热点短码冷却期结束并回落至冷态: shortCode={}, estimatedCount={}, coolingDuration={}",
                                shortCode,
                                currentCount,
                                coolingDuration
                        );
                    } else {
                        mapEntry.setValue(new HotkeyStatus(
                                shortCode,
                                currentCount,
                                HotkeyState.COOLING,
                                current.promotedAt(),
                                current.coolingStartedAt(),
                                now
                        ));
                    }
                }
            }

            // 第二遍：检查新上榜且未追踪的冷态短码是否达到晋升阈值（COLD -> HOT_L1）
            for (HotkeyEntry entry : entries) {
                if (entry == null) {
                    continue;
                }
                String shortCode = entry.key();
                if (!suppressedVersions.containsKey(shortCode)
                        && !tracked.containsKey(shortCode)
                        && entry.estimatedCount() >= promoteThreshold) {
                    HotkeyStatus promoted = new HotkeyStatus(
                            shortCode,
                            entry.estimatedCount(),
                            HotkeyState.HOT_L1,
                            now,
                            null,
                            now
                    );
                    tracked.put(shortCode, promoted);
                    coldToHotCounter.increment();
                    log.info(
                            "热点短码晋升至 L1 延长缓存: shortCode={}, estimatedCount={}, promoteThreshold={}, hotL1LogicalTtlSeconds={}",
                            shortCode,
                            entry.estimatedCount(),
                            promoteThreshold,
                            properties.hotL1LogicalTtlSeconds()
                    );
                }
            }

            snapshot = PromotionSnapshot.from(tracked);
        }
    }

    @Override
    public boolean isHot(String shortCode) {
        if (shortCode == null || shortCode.isBlank()) {
            return false;
        }
        return snapshot.activeHotKeys().contains(shortCode);
    }

    @Override
    public HotkeyState stateOf(String shortCode) {
        if (shortCode == null || shortCode.isBlank()) {
            return HotkeyState.COLD;
        }
        HotkeyStatus status = snapshot.trackedStatuses().get(shortCode);
        return status != null ? status.state() : HotkeyState.COLD;
    }

    @Override
    public Optional<HotkeyStatus> statusOf(String shortCode) {
        if (shortCode == null || shortCode.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(snapshot.trackedStatuses().get(shortCode));
    }

    @Override
    public List<HotkeyStatus> activeAndCoolingStatuses() {
        return snapshot.orderedStatuses();
    }

    @Override
    public int activeHotCount() {
        return snapshot.activeHotCount();
    }

    @Override
    public int coolingCount() {
        return snapshot.coolingCount();
    }

    @Override
    public void recordL1HotPromotion() {
        l1PromotionsCounter.increment();
    }

    @Override
    public void evictAll(Collection<String> shortCodes) {
        if (shortCodes == null || shortCodes.isEmpty()) {
            return;
        }
        synchronized (reconcileLock) {
            boolean changed = false;
            for (String shortCode : shortCodes) {
                if (shortCode != null && !shortCode.isBlank()) {
                    if (tracked.remove(shortCode) != null) {
                        changed = true;
                    }
                }
            }
            if (changed) {
                snapshot = PromotionSnapshot.from(tracked);
            }
        }
    }

    @Override
    public void suppressAll(Collection<String> shortCodes) {
        suppressAll(shortCodes, 0L);
    }

    @Override
    public void suppressAll(Collection<String> shortCodes, long banVersion) {
        updateSuppression(shortCodes, banVersion, true);
    }

    @Override
    public void unsuppressAll(Collection<String> shortCodes) {
        unsuppressAll(shortCodes, 0L);
    }

    @Override
    public void unsuppressAll(Collection<String> shortCodes, long banVersion) {
        updateSuppression(shortCodes, banVersion, false);
    }

    private void updateSuppression(Collection<String> shortCodes, long banVersion, boolean suppress) {
        if (shortCodes == null || shortCodes.isEmpty()) {
            return;
        }
        synchronized (reconcileLock) {
            LinkedHashMap<String, Long> target = suppress ? suppressedVersions : unblockedVersions;
            LinkedHashMap<String, Long> opposite = suppress ? unblockedVersions : suppressedVersions;
            boolean changed = false;
            for (String shortCode : shortCodes) {
                if (shortCode == null || shortCode.isBlank()) {
                    continue;
                }
                Long currentVersion = target.getOrDefault(shortCode, opposite.get(shortCode));
                if (currentVersion != null && banVersion < currentVersion) {
                    continue;
                }
                opposite.remove(shortCode);
                target.putLast(shortCode, banVersion);
                if (target.size() > MAX_VERSIONS_PER_STATE) {
                    target.pollFirstEntry();
                }
                if (suppress && tracked.remove(shortCode) != null) {
                    changed = true;
                }
            }
            if (changed) {
                snapshot = PromotionSnapshot.from(tracked);
            }
        }
    }

    private static boolean hasElapsed(Instant start, Instant now, Duration required) {
        if (start == null) {
            return true;
        }
        return Duration.between(start, now).compareTo(required) >= 0;
    }

    private static Counter registerTransitionCounter(MeterRegistry meterRegistry, HotkeyState from, HotkeyState to) {
        return Counter.builder(TRANSITIONS_METRIC)
                .description("Number of hotkey hysteresis state machine transitions")
                .tag(FROM_TAG, from.tagValue())
                .tag(TO_TAG, to.tagValue())
                .register(meterRegistry);
    }

    private record PromotionSnapshot(
            Set<String> activeHotKeys,
            Map<String, HotkeyStatus> trackedStatuses,
            List<HotkeyStatus> orderedStatuses,
            int activeHotCount,
            int coolingCount
    ) {
        private static final PromotionSnapshot EMPTY =
                new PromotionSnapshot(Set.of(), Map.of(), List.of(), 0, 0);

        private static PromotionSnapshot from(Map<String, HotkeyStatus> tracked) {
            if (tracked.isEmpty()) {
                return EMPTY;
            }
            Set<String> hotKeys = new HashSet<>();
            List<HotkeyStatus> ordered = new ArrayList<>(tracked.size());
            int hotCount = 0;
            int coolingCount = 0;
            for (HotkeyStatus status : tracked.values()) {
                ordered.add(status);
                if (status.state() == HotkeyState.HOT_L1) {
                    hotKeys.add(status.shortCode());
                    hotCount++;
                } else if (status.state() == HotkeyState.COOLING) {
                    coolingCount++;
                }
            }
            ordered.sort(STATUS_COMPARATOR);
            return new PromotionSnapshot(
                    Set.copyOf(hotKeys),
                    Map.copyOf(tracked),
                    List.copyOf(ordered),
                    hotCount,
                    coolingCount
            );
        }
    }
}
