package com.alksv1.campaignlink.hotkey.service;

import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.model.HotkeyState;
import com.alksv1.campaignlink.hotkey.model.HotkeyStatus;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 热点短码滞回晋升与 L1 延长缓存状态机管理器。
 *
 * <p>写路径 {@link #reconcile(List)} 由 {@link HotkeyDetector} 单一后台线程在每次批量更新或半衰期衰减后驱动；
 * 读路径 {@link #isHot(String)} 与 {@link #stateOf(String)} 严格无锁读取不可变 volatile 快照，
 * 保障 302 跳转热路径零锁竞争。</p>
 */
public interface HotkeyPromotionManager {

    /**
     * 基于最新的 Top-K 热点快照对账并推进滞回状态机，发布新的不可变读快照。
     */
    void reconcile(List<HotkeyEntry> topKSnapshot);

    /**
     * 无锁判断指定短码当前是否处于 {@link HotkeyState#HOT_L1} 晋升态。
     */
    boolean isHot(String shortCode);

    /**
     * 无锁查询指定短码当前所处滞回状态（未追踪返回 {@link HotkeyState#COLD}）。
     */
    HotkeyState stateOf(String shortCode);

    /**
     * 无锁查询指定短码当前受追踪的完整状态快照（{@code HOT_L1} 或 {@code COOLING}）。
     */
    Optional<HotkeyStatus> statusOf(String shortCode);

    /**
     * 无锁返回所有当前处于 {@link HotkeyState#HOT_L1} 或 {@link HotkeyState#COOLING} 状态的不可变快照列表。
     */
    List<HotkeyStatus> activeAndCoolingStatuses();

    /**
     * 无锁返回当前处于 {@link HotkeyState#HOT_L1} 状态的短码数量。
     */
    int activeHotCount();

    /**
     * 无锁返回当前处于 {@link HotkeyState#COOLING} 状态的短码数量。
     */
    int coolingCount();

    /**
     * 记录一次由 {@link HotkeyState#HOT_L1} 触发的 L1 延长逻辑 TTL 写入/刷新成功事件。
     */
    void recordL1HotPromotion();

    /**
     * 立即将指定短码集合移出 {@link HotkeyState#HOT_L1} / {@link HotkeyState#COOLING} 追踪态并原子发布新快照。
     */
    void evictAll(Collection<String> shortCodes);

    /**
     * 抑制指定短码集合在封禁期间被后台对账重新晋升至 {@link HotkeyState#HOT_L1}，同时立即将其移出追踪态。
     */
    default void suppressAll(Collection<String> shortCodes) {
        evictAll(shortCodes);
    }

    /**
     * 按短码忽略旧版本封禁，只有接受封禁时才移出追踪态。默认委托给兼容的无版本实现。
     */
    default void suppressAll(Collection<String> shortCodes, long banVersion) {
        suppressAll(shortCodes);
    }

    /**
     * 解除指定短码集合的热点晋升抑制（解封后允许重新参与热点晋升）。
     */
    default void unsuppressAll(Collection<String> shortCodes) {
    }

    /**
     * 按短码解除抑制并保留解封版本，防止迟到的旧封禁重新生效。默认委托给兼容的无版本实现。
     */
    default void unsuppressAll(Collection<String> shortCodes, long banVersion) {
        unsuppressAll(shortCodes);
    }
}
