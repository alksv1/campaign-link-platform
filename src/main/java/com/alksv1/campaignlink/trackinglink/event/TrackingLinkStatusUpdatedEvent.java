package com.alksv1.campaignlink.trackinglink.event;

/**
 * 短链状态变更领域事件。
 * <p>
 * 由 {@code TrackingLinkServiceImpl#updateStatus} 在数据库更新成功后发布，供缓存失效监听器在事务提交后
 * （{@code AFTER_COMMIT}）精准删除该短码对应的 L2 Redis 路由快照。
 */
public record TrackingLinkStatusUpdatedEvent(long trackingLinkId, String shortCode) {
}
