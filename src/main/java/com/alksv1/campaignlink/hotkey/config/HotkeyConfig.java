package com.alksv1.campaignlink.hotkey.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 热点探测模块配置，注册 {@link HotkeyProperties} 属性绑定。
 */
@Configuration
@EnableConfigurationProperties(HotkeyProperties.class)
public class HotkeyConfig {
}
