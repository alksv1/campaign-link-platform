package com.alksv1.campaignlink.stats.support;

/**
 * 点击统计批次消息序列化或反序列化失败异常（用于消费端区分毒丸消息与瞬态数据库异常）。
 */
public class ClickStatsMessageCodecException extends RuntimeException {

    public ClickStatsMessageCodecException(String message) {
        super(message);
    }

    public ClickStatsMessageCodecException(String message, Throwable cause) {
        super(message, cause);
    }
}
