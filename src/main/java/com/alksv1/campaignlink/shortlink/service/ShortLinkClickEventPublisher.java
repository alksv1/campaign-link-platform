package com.alksv1.campaignlink.shortlink.service;

import com.alksv1.campaignlink.shortlink.event.ShortLinkClickEvent;

/**
 * 短链点击事件发布端口：将跳转热路径与具体业务统计实现彻底解耦。
 */
public interface ShortLinkClickEventPublisher {

    void publish(ShortLinkClickEvent event);
}
