package com.alksv1.campaignlink.risk.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 风控封禁模块配置，注册 {@link RiskControlProperties} 属性绑定。
 */
@Configuration
@EnableConfigurationProperties(RiskControlProperties.class)
public class RiskControlConfig {
}
