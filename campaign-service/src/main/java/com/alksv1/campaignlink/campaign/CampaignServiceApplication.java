package com.alksv1.campaignlink.campaign;

import com.alksv1.campaignlink.campaign.outbox.PolicySyncProperties;
import com.alksv1.campaignlink.campaign.stats.ClickStatsRocketMqProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;
import java.time.ZoneId;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties({PolicySyncProperties.class, ClickStatsRocketMqProperties.class})
public class CampaignServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(CampaignServiceApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.system(ZoneId.of("Asia/Shanghai"));
    }
}
