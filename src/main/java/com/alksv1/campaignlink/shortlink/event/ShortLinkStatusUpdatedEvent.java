package com.alksv1.campaignlink.shortlink.event;

/**
 * 单条短链状态变更领域事件。
 * <p>
 * 由 {@code ShortLinkCoreServiceImpl#updateStatus} 在数据库更新事务内发布，供路由缓存监听器在
 * {@code AFTER_COMMIT} 阶段精准清理 L2/L1 并广播失效。
 */
public record ShortLinkStatusUpdatedEvent(String shortCode) {
}
