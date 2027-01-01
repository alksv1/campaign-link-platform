package com.alksv1.campaignlink.shortlink.mapper;

import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:short_link_mapper_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "management.health.redis.enabled=false",
        "short-link.cache.bloom.warmup-on-startup=false"
})
@Transactional
class ShortLinkMapperTest {

    @Autowired
    private ShortLinkMapper shortLinkMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void insertsQueriesAndEnforcesUniqueConstraintsAndCaseSensitivity() {
        ShortLink first = buildLink("req-1", "AbCd1234", "https://example.com/1", "ACTIVE", "NORMAL", "camp-1");
        assertThat(shortLinkMapper.insert(first)).isEqualTo(1);
        assertThat(first.getId()).isPositive();

        ShortLink differentCase = buildLink("req-2", "abcd1234", "https://example.com/2", "DISABLED", "NORMAL", "camp-1");
        assertThat(shortLinkMapper.insert(differentCase)).isEqualTo(1);

        ShortLink byId = shortLinkMapper.findById(first.getId());
        assertThat(byId).isNotNull();
        assertThat(byId.getRequestId()).isEqualTo("req-1");
        assertThat(byId.getShortCode()).isEqualTo("AbCd1234");
        assertThat(byId.getStatus()).isEqualTo("ACTIVE");
        assertThat(byId.getPolicyStatus()).isEqualTo("NORMAL");
        assertThat(byId.getSyncVersion()).isZero();
        assertThat(byId.getCreatedAt()).isNotNull();
        assertThat(byId.getUpdatedAt()).isNotNull();

        assertThat(shortLinkMapper.findByRequestId("req-2").getShortCode()).isEqualTo("abcd1234");
        assertThat(shortLinkMapper.findByShortCode("AbCd1234").getId()).isEqualTo(first.getId());
        assertThat(shortLinkMapper.findByShortCode("abcd1234").getId()).isEqualTo(differentCase.getId());
        assertThat(shortLinkMapper.findByShortCode("NoSuch01")).isNull();

        ShortLink dupReq = buildLink("req-1", "Uniq0001", "https://example.com/dup", "ACTIVE", "NORMAL", "camp-1");
        assertThatThrownBy(() -> shortLinkMapper.insert(dupReq)).isInstanceOf(DuplicateKeyException.class);

        ShortLink dupCode = buildLink("req-3", "AbCd1234", "https://example.com/dup", "ACTIVE", "NORMAL", "camp-1");
        assertThatThrownBy(() -> shortLinkMapper.insert(dupCode)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void updatesTargetUrlStatusAndBatchSyncPolicyWithoutCrossMutation() {
        ShortLink link1 = buildLink("req-u1", "Updt0001", "https://example.com/v1", "ACTIVE", "NORMAL", "camp-sync");
        ShortLink link2 = buildLink("req-u2", "Updt0002", "https://example.com/v1", "DISABLED", "NORMAL", "camp-sync");
        ShortLink other = buildLink("req-u3", "Othr0001", "https://example.com/other", "ACTIVE", "NORMAL", "camp-other");
        shortLinkMapper.insert(link1);
        shortLinkMapper.insert(link2);
        shortLinkMapper.insert(other);

        LocalDateTime earlier = LocalDateTime.of(2020, 1, 1, 0, 0, 0);
        jdbcTemplate.update("UPDATE short_link SET updated_at = ? WHERE id = ?", earlier, link1.getId());

        assertThat(shortLinkMapper.updateTargetUrlByShortCode("Updt0001", "https://example.com/v2")).isEqualTo(1);
        ShortLink updatedUrl = shortLinkMapper.findByShortCode("Updt0001");
        assertThat(updatedUrl.getTargetUrl()).isEqualTo("https://example.com/v2");
        assertThat(updatedUrl.getUpdatedAt()).isAfter(earlier);

        assertThat(shortLinkMapper.findShortCodesBySyncVersion("default", "MARKETING", "camp-sync", 1L)).isEmpty();

        LocalDateTime start = LocalDateTime.of(2026, 6, 1, 0, 0, 0);
        LocalDateTime end = LocalDateTime.of(2026, 6, 30, 23, 59, 59);
        int affected = shortLinkMapper.batchSyncPolicy(
                "default", "MARKETING", "camp-sync", 1L, "BLOCKED", start, end, true
        );
        assertThat(affected).isEqualTo(2);
        assertThat(shortLinkMapper.findShortCodesBySyncVersion("default", "MARKETING", "camp-sync", 1L))
                .containsExactlyInAnyOrder("Updt0001", "Updt0002");

        ShortLink blocked1 = shortLinkMapper.findByShortCode("Updt0001");
        ShortLink blocked2 = shortLinkMapper.findByShortCode("Updt0002");
        ShortLink untouchedOther = shortLinkMapper.findByShortCode("Othr0001");
        assertThat(blocked1.getPolicyStatus()).isEqualTo("BLOCKED");
        assertThat(blocked1.getStatus()).isEqualTo("ACTIVE");
        assertThat(blocked1.getValidFrom()).isEqualTo(start);
        assertThat(blocked1.getValidUntil()).isEqualTo(end);
        assertThat(blocked1.getSyncVersion()).isEqualTo(1L);
        assertThat(blocked2.getPolicyStatus()).isEqualTo("BLOCKED");
        assertThat(blocked2.getStatus()).isEqualTo("DISABLED");
        assertThat(untouchedOther.getPolicyStatus()).isEqualTo("NORMAL");
        assertThat(untouchedOther.getSyncVersion()).isZero();

        // Stale version ignored
        assertThat(shortLinkMapper.batchSyncPolicy(
                "default", "MARKETING", "camp-sync", 1L, "NORMAL", null, null, false
        )).isZero();

        // Higher version with updateWindow=false preserves validFrom/validUntil and link own status
        assertThat(shortLinkMapper.batchSyncPolicy(
                "default", "MARKETING", "camp-sync", 2L, "NORMAL", null, null, false
        )).isEqualTo(2);
        ShortLink unblocked2 = shortLinkMapper.findByShortCode("Updt0002");
        assertThat(unblocked2.getPolicyStatus()).isEqualTo("NORMAL");
        assertThat(unblocked2.getStatus()).isEqualTo("DISABLED");
        assertThat(unblocked2.getValidFrom()).isEqualTo(start);
        assertThat(unblocked2.getValidUntil()).isEqualTo(end);
        assertThat(unblocked2.getSyncVersion()).isEqualTo(2L);
        assertThat(shortLinkMapper.findShortCodesBySyncVersion("default", "MARKETING", "camp-sync", 1L)).isEmpty();

        // Updating link own status never touches policy_status
        assertThat(shortLinkMapper.updateStatusByShortCode("Updt0001", "DISABLED")).isEqualTo(1);
        assertThat(shortLinkMapper.findByShortCode("Updt0001").getStatus()).isEqualTo("DISABLED");
        assertThat(shortLinkMapper.findByShortCode("Updt0001").getPolicyStatus()).isEqualTo("NORMAL");
    }

    @Test
    void paginatesShortCodesByIdAscendingForBloomWarmup() {
        ShortLink l1 = buildLink("req-p1", "Page0001", "https://example.com/1", "ACTIVE", "NORMAL", "camp-p");
        ShortLink l2 = buildLink("req-p2", "Page0002", "https://example.com/2", "ACTIVE", "NORMAL", "camp-p");
        ShortLink l3 = buildLink("req-p3", "Page0003", "https://example.com/3", "ACTIVE", "NORMAL", "camp-p");
        shortLinkMapper.insert(l1);
        shortLinkMapper.insert(l2);
        shortLinkMapper.insert(l3);

        List<ShortLink> page1 = shortLinkMapper.selectShortCodePageAfterId(0L, 2);
        assertThat(page1).extracting(ShortLink::getShortCode).containsExactly("Page0001", "Page0002");

        List<ShortLink> page2 = shortLinkMapper.selectShortCodePageAfterId(page1.getLast().getId(), 2);
        assertThat(page2).extracting(ShortLink::getShortCode).containsExactly("Page0003");

        assertThat(shortLinkMapper.selectShortCodePageAfterId(page2.getLast().getId(), 2)).isEmpty();
    }

    private static ShortLink buildLink(
            String requestId,
            String shortCode,
            String targetUrl,
            String status,
            String policyStatus,
            String bizId
    ) {
        ShortLink link = new ShortLink();
        link.setRequestId(requestId);
        link.setShortCode(shortCode);
        link.setTargetUrl(targetUrl);
        link.setStatus(status);
        link.setPolicyStatus(policyStatus);
        link.setAppId("default");
        link.setBizType("MARKETING");
        link.setBizId(bizId);
        link.setSyncVersion(0L);
        return link;
    }
}
