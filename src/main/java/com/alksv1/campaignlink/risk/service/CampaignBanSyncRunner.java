package com.alksv1.campaignlink.risk.service;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.risk.config.RiskControlProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * 应用启动风控封禁态同步器：从 MySQL 加载所有 {@code status='BLOCKED'} 的活动，预热至本机内存与 Redis 封禁闸门，
 * 确保进程重启或 Redis 重建后绝不丢失活跃风控封禁规则；任何异常均 fail-open 不阻塞应用启动。
 */
@Component
public class CampaignBanSyncRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CampaignBanSyncRunner.class);

    private final CampaignMapper campaignMapper;
    private final CampaignBanRegistry campaignBanRegistry;
    private final RiskControlProperties properties;

    public CampaignBanSyncRunner(
            CampaignMapper campaignMapper,
            CampaignBanRegistry campaignBanRegistry,
            RiskControlProperties properties
    ) {
        this.campaignMapper = Objects.requireNonNull(campaignMapper, "campaignMapper must not be null");
        this.campaignBanRegistry = Objects.requireNonNull(campaignBanRegistry, "campaignBanRegistry must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.banSyncOnStartup()) {
            return;
        }
        try {
            List<Campaign> blockedCampaigns = campaignMapper.findBlockedCampaigns();
            int count = blockedCampaigns == null ? 0 : blockedCampaigns.size();
            if (count > 0) {
                campaignBanRegistry.syncBlockedCampaigns(blockedCampaigns);
            }
            log.info("启动同步风控封禁态完成: blockedCount={}", count);
        } catch (RuntimeException exception) {
            log.warn("启动同步风控封禁态失败，已忽略以保障应用正常启动", exception);
        }
    }
}
