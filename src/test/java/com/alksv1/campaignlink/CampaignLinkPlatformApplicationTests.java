package com.alksv1.campaignlink;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
        "spring.flyway.enabled=false",
        "campaign-link.cache.bloom.warmup-on-startup=false"
})
class CampaignLinkPlatformApplicationTests {

    @Test
    void contextLoads() {
    }

}
