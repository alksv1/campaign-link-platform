package com.alksv1.campaignlink;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:app_context_load_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "management.health.redis.enabled=false",
        "campaign-link.cache.bloom.warmup-on-startup=false",
        "campaign-link.cache.invalidation-pubsub.enabled=false"
})
class CampaignLinkPlatformApplicationTests {

    @Test
    void contextLoads() {
    }
}
