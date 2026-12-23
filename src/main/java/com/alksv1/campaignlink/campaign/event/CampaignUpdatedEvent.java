package com.alksv1.campaignlink.campaign.event;

/**
 * 活动更新领域事件。
 * <p>
 * 由 {@code CampaignServiceImpl#update} 在数据库更新成功后发布，供缓存失效监听器在事务提交后
 * （{@code AFTER_COMMIT}）批量清理该活动名下所有短链的 L2 Redis 路由快照，
 * 避免活动模块反向依赖短链模块或缓存模块。
 */
public record CampaignUpdatedEvent(long campaignId) {
}
