package com.alksv1.campaignlink.shortlink.event;

import java.util.List;

/**
 * 按业务归属对象批量同步短链领域事件。
 * <p>
 * 在数据库事务内携带预查的受影响短码列表发布，供路由缓存监听器在 {@code AFTER_COMMIT} 阶段无 DB 查询地批量清理 L2/L1 并广播失效。
 */
public record ShortLinkBatchSyncedEvent(
        String bizType,
        String bizId,
        List<String> shortCodes,
        String trigger
) {

    public ShortLinkBatchSyncedEvent {
        shortCodes = shortCodes == null ? List.of() : List.copyOf(shortCodes);
    }
}
