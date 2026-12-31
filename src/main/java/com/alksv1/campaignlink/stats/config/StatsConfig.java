package com.alksv1.campaignlink.stats.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 点击统计模块配置，注册异步点击聚合与批量落库属性绑定。
 */
@Configuration
@EnableConfigurationProperties(AsyncStatsProperties.class)
public class StatsConfig {
}
