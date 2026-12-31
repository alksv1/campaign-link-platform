package com.alksv1.campaignlink.risk.service;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.risk.model.BanState;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;

/**
 * 单调版本号保护的双层风控封禁闸门（JVM 本地内存 + Redis 共享封禁键 {@code cl:ban:campaign:{campaignId}}）。
 * <p>
 * 优先级严格高于 L1 Caffeine、延长逻辑过期（{@code HOT_L1}）、陈旧条目兜底（{@code STALE_HIT}）与 L2 Redis 路由缓存。
 */
public interface CampaignBanRegistry {

    /**
     * 以单调版本号守卫将封禁态应用到本机内存缓存：仅当 {@code incoming.banVersion() >= existing.banVersion()}
     * （且同版本不允许从封禁降级为解封）时生效，严格拒绝乱序旧版本覆盖。
     */
    boolean applyLocalState(BanState incoming);

    /**
     * O(1) 无锁判断指定活动当前在本机是否处于风控封禁态（跳转热路径零 Redis RTT）。
     */
    boolean isBlockedLocally(long campaignId);

    /**
     * 结合本机单调封禁态与路由快照判断该活动当前是否应被风控拦截。
     */
    boolean isBlocked(long campaignId, String snapshotCampaignStatus, long snapshotBanVersion);

    /**
     * 无锁查询指定活动当前在本机记录的封禁态快照。
     */
    Optional<BanState> localState(long campaignId);

    /**
     * 无锁查询指定活动当前在本机记录的最大 {@code banVersion}（未记录返回 {@code 0}）。
     */
    long currentBanVersion(long campaignId);

    /**
     * 封禁事务提交后写入风控封禁态：先更新本机内存实现 0ms 生效，再通过版本化 Lua 脚本原子写入 Redis。
     */
    void recordBlock(long campaignId, long banVersion, String reason, Instant updatedAt);

    /**
     * 解封事务提交后写入风控解封态：先通过版本化 Lua 脚本原子写入 Redis，再更新本机内存状态。
     */
    void recordUnblock(long campaignId, long banVersion, Instant updatedAt);

    /**
     * 从 Redis 共享封禁键同步指定活动的最新封禁态（仅用于 L2 命中 / 回源路径，绝不用于 L1 热路径；Redis 异常或熔断时 fail-open）。
     */
    Optional<BanState> refreshFromRedis(long campaignId);

    /**
     * 观察来自 L2/MySQL 的路由快照并执行单调版本自愈（若本节点漏收早期事件可自动收敛，绝不因旧快照回退版本）。
     */
    void observeSnapshot(long campaignId, String campaignStatus, long banVersion);

    /**
     * 启动时将 MySQL 中所有处于 {@code BLOCKED} 状态的活动同步到本机与 Redis 封禁闸门。
     */
    void syncBlockedCampaigns(Collection<Campaign> blockedCampaigns);

    /**
     * 记录已封禁活动关联的短码映射，使已强删 L1/L2 的封禁热链在后续请求中可 0 Redis / 0 MySQL 直接拦截返回 410。
     */
    void registerBlockedShortCodes(long campaignId, Collection<String> shortCodes);

    /**
     * 清除活动解封后的短码映射。
     */
    void clearBlockedShortCodes(Collection<String> shortCodes);

    /**
     * O(1) 无锁按短码查询是否关联到本机活跃封禁活动（仅在关联活动当前仍处于 {@code blocked=true} 时返回）。
     */
    Optional<BanState> findBlockedStateByShortCode(String shortCode);

    /**
     * 记录一次由风控封禁闸门拦截并返回 410 的跳转请求。
     */
    void recordRedirectBlocked();

    /**
     * 返回当前本机追踪且处于活跃封禁态的活动数量。
     */
    int activeBlockedCount();
}
