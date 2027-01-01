package com.alksv1.campaignlink.shortlink.redirect;

import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import com.alksv1.campaignlink.common.contract.shortlink.CreateShortLinkRequest;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.service.ShortLinkService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus.BLOCKED;
import static com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus.NORMAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:policy_window;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "short-link.cache.bloom.enabled=false",
        "short-link.cache.l2.enabled=false"
})
@AutoConfigureMockMvc
class PolicyWindowIntegrationTest {
    private static final LocalDateTime JAN_1 = LocalDateTime.of(2026, 1, 1, 0, 0);
    private static final LocalDateTime JAN_31 = JAN_1.withDayOfMonth(31);

    @TestConfiguration
    static class FixedTime {
        @Bean
        @Primary
        Clock clock() {
            return Clock.fixed(Instant.parse("2026-01-20T12:00:00Z"), ZoneOffset.UTC);
        }
    }

    @Autowired ShortLinkService links;
    @Autowired MockMvc mvc;

    @Test
    void extendingCampaignToFebruaryPreservesEarlierLinkExpiry() throws Exception {
        var jan15 = JAN_1.withDayOfMonth(15);
        var feb28 = LocalDateTime.of(2026, 2, 28, 0, 0);
        var link = links.create(new CreateShortLinkRequest("custom", "default", "MARKETING", "extend",
                "https://example.com", null, jan15, ShortLinkStatus.ACTIVE, NORMAL, JAN_1, JAN_31, 0L));
        assertThat(link.policyValidUntil()).isEqualTo(JAN_31);

        links.batchSyncPolicy(new BatchSyncPolicyRequest("default", "MARKETING", "extend", 1L, NORMAL, JAN_1, feb28));

        var updated = links.getByShortCode(link.shortCode());
        assertThat(updated.validUntil()).isEqualTo(jan15);
        assertThat(updated.policyValidUntil()).isEqualTo(feb28);
        mvc.perform(get("/r/{code}", link.shortCode()))
                .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("SHORT_LINK_EXPIRED"));
    }

    @Test
    void blockBeforeShorteningThenUnblockConvergesToJanuary10() throws Exception {
        var jan10 = JAN_1.withDayOfMonth(10);
        var link = links.create(new CreateShortLinkRequest("reordered", "default", "MARKETING", "shorten",
                "https://example.com", null, null, ShortLinkStatus.ACTIVE, NORMAL, JAN_1, JAN_31, 0L));
        var shorten = new BatchSyncPolicyRequest("default", "MARKETING", "shorten", 1L, NORMAL, JAN_1, jan10);
        var block = new BatchSyncPolicyRequest("default", "MARKETING", "shorten", 2L, BLOCKED, JAN_1, jan10);
        var unblock = new BatchSyncPolicyRequest("default", "MARKETING", "shorten", 3L, NORMAL, JAN_1, jan10);

        mvc.perform(get("/r/{code}", link.shortCode())).andExpect(status().isFound());
        assertThat(links.batchSyncPolicy(block).applied()).isTrue();
        assertThat(links.getByShortCode(link.shortCode()).policyValidUntil()).isEqualTo(jan10);
        assertThat(links.batchSyncPolicy(shorten).applied()).isFalse();
        mvc.perform(get("/r/{code}", link.shortCode()))
                .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("SHORT_LINK_BLOCKED"));
        assertThat(links.batchSyncPolicy(unblock).applied()).isTrue();

        var updated = links.getByShortCode(link.shortCode());
        assertThat(updated.syncVersion()).isEqualTo(3L);
        assertThat(updated.policyStatus()).isEqualTo(NORMAL);
        assertThat(updated.policyValidUntil()).isEqualTo(jan10);
        assertThat(updated.validUntil()).isNull();
        mvc.perform(get("/r/{code}", link.shortCode()))
                .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("SHORT_LINK_EXPIRED"));
    }

    @Test
    void policyStartRestrictsAnAlreadyStartedLinkUntilCleared() throws Exception {
        var link = links.create(new CreateShortLinkRequest("future", "default", "MARKETING", "start",
                "https://example.com", JAN_1, null, ShortLinkStatus.ACTIVE, NORMAL, JAN_31, null, 0L));
        mvc.perform(get("/r/{code}", link.shortCode()))
                .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("SHORT_LINK_NOT_STARTED"));

        links.batchSyncPolicy(new BatchSyncPolicyRequest("default", "MARKETING", "start", 1L, NORMAL, null, null));
        mvc.perform(get("/r/{code}", link.shortCode())).andExpect(status().isFound());
    }
}
