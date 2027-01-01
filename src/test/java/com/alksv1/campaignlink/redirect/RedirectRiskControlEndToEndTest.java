package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_risk_e2e;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false",
        "campaign-link.cache.l1.enabled=true",
        "campaign-link.cache.l1.logical-expire-enabled=true",
        "campaign-link.cache.l2.enabled=false"
})
@AutoConfigureMockMvc
class RedirectRiskControlEndToEndTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private LocalRouteCache localRouteCache;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private RedisRouteCache redisRouteCache;

    @MockitoBean
    private RouteCacheInvalidationBroadcaster invalidationBroadcaster;

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM click_stats_minute");
        jdbcTemplate.update("DELETE FROM click_batch_dedup");
        jdbcTemplate.update("DELETE FROM click_event");
        jdbcTemplate.update("DELETE FROM tracking_link");
        jdbcTemplate.update("DELETE FROM campaign");
    }

    @Test
    void blockingCampaignEvictsL2L1AndPublishesBroadcastThenReturns410AndRecoversOnUnblock() throws Exception {
        long campaignId = insertCampaign("风控封禁演练活动", "ACTIVE");
        String shortCode = "BlockE2E";
        insertTrackingLink(campaignId, "douyin", shortCode, "https://example.com/landing", "ACTIVE");

        // Warm L1 cache and verify 302
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/landing"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);

        // Block campaign -> AFTER_COMMIT deletes L2, evicts L1, publishes Pub/Sub broadcast
        mvc.perform(post("/api/campaigns/{id}/block", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"e2e-takedown"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("BLOCKED"))
                .andExpect(jsonPath("$.banVersion").value(1));

        assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        verify(redisRouteCache).evictAll(List.of(shortCode));
        verify(invalidationBroadcaster).publish(List.of(shortCode));

        // Subsequent redirect misses L1/L2, reads BLOCKED from DB, caches BLOCKED in L1 -> 410 Gone (CAMPAIGN_BLOCKED)
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));
        LocalRouteCache.LookupResult blockedCached = localRouteCache.lookup(shortCode);
        assertThat(blockedCached.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(blockedCached.snapshot().campaignStatus()).isEqualTo("BLOCKED");

        // Second request serves 410 directly from L1 without hitting DB again
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));

        // Unblock back to ACTIVE -> AFTER_COMMIT evicts cached BLOCKED entry, then 302 recovers cleanly
        mvc.perform(post("/api/campaigns/{id}/unblock", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetStatus":"ACTIVE"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.banVersion").value(2));
        assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/landing"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        LocalRouteCache.LookupResult activeCached = localRouteCache.lookup(shortCode);
        assertThat(activeCached.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(activeCached.snapshot().campaignStatus()).isEqualTo("ACTIVE");
    }

    private long insertCampaign(String name, String status) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private long insertTrackingLink(long campaignId, String channel, String shortCode, String targetUrl, String status) {
        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl(targetUrl);
        link.setStatus(status);
        trackingLinkMapper.insert(link);
        return link.getId();
    }
}
