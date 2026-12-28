package com.alksv1.campaignlink.trackinglink.event;

/**
 * 短链创建领域事件。
 * <p>
 * 由 {@code TrackingLinkServiceImpl#create} 在短链落库成功后发布，供布隆过滤器事件监听器同步将新短码写入
 * Redis BitMap，确保接口返回 HTTP 201 之前该短码已对所有实例可见，避免出现假阴性误拦（404）。
 */
public record TrackingLinkCreatedEvent(long trackingLinkId, String shortCode) {
}
