package com.alksv1.campaignlink.shortlink.event;

/**
 * 短链核心创建领域事件。
 * <p>
 * 由 {@code ShortLinkCoreServiceImpl#createShortLink} 在创建事务内发布，供布隆过滤器监听器在事务提交后
 * （{@code AFTER_COMMIT}）将新短码写入 Redis BitMap，确保接口返回前该短码已对全实例可见且回滚不污染位图。
 */
public record ShortLinkCreatedEvent(long shortLinkId, String shortCode) {
}
