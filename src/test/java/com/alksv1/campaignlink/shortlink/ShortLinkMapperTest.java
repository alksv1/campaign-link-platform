package com.alksv1.campaignlink.shortlink;

import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:short_link_mapper;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@Transactional
class ShortLinkMapperTest {

    @Autowired
    private ShortLinkMapper shortLinkMapper;

    @Test
    void insertsSelectsCaseSensitivelyAndEnforcesUniqueShortCode() {
        LocalDateTime validFrom = LocalDateTime.of(2026, 6, 1, 10, 30, 45);
        LocalDateTime validUntil = LocalDateTime.of(2026, 6, 30, 23, 59, 59);

        ShortLink upper = newShortLink("AbCd1234", "https://example.com/upper", ShortLinkStatus.ACTIVE, null,
                validFrom, validUntil, "MARKETING", "101", 1L);
        assertThat(shortLinkMapper.insert(upper)).isEqualTo(1);
        assertThat(upper.getId()).isPositive();

        ShortLink lower = newShortLink("abcd1234", "https://example.com/lower", ShortLinkStatus.DISABLED,
                "TRACKING_LINK_DISABLED", null, null, "MARKETING", "101", 1L);
        assertThat(shortLinkMapper.insert(lower)).isEqualTo(1);

        ShortLink foundUpper = shortLinkMapper.selectByShortCode("AbCd1234");
        assertThat(foundUpper).isNotNull();
        assertThat(foundUpper.getTargetUrl()).isEqualTo("https://example.com/upper");
        assertThat(foundUpper.getStatus()).isEqualTo(ShortLinkStatus.ACTIVE);
        assertThat(foundUpper.getStatusReason()).isNull();
        assertThat(foundUpper.getValidFrom()).isEqualTo(validFrom);
        assertThat(foundUpper.getValidUntil()).isEqualTo(validUntil);
        assertThat(foundUpper.getAppId()).isEqualTo("campaign-link");
        assertThat(foundUpper.getBizType()).isEqualTo("MARKETING");
        assertThat(foundUpper.getBizId()).isEqualTo("101");
        assertThat(foundUpper.getSyncVersion()).isEqualTo(1L);
        assertThat(foundUpper.getCreatedAt()).isNotNull();
        assertThat(foundUpper.getUpdatedAt()).isNotNull();

        ShortLink foundLower = shortLinkMapper.selectByShortCode("abcd1234");
        assertThat(foundLower).isNotNull();
        assertThat(foundLower.getStatus()).isEqualTo(ShortLinkStatus.DISABLED);
        assertThat(foundLower.getStatusReason()).isEqualTo("TRACKING_LINK_DISABLED");

        assertThat(shortLinkMapper.selectByShortCode("ABCD1234")).isNull();

        ShortLink duplicate = newShortLink("AbCd1234", "https://example.com/dup", ShortLinkStatus.ACTIVE, null,
                null, null, "MARKETING", "102", 0L);
        assertThatThrownBy(() -> shortLinkMapper.insert(duplicate))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void enforcesMonotonicSyncVersionGuardAndSupportsSelectiveStatusOverrides() {
        shortLinkMapper.insert(newShortLink("Sync0001", "https://example.com/1", ShortLinkStatus.ACTIVE, null,
                null, null, "MARKETING", "200", 2L));
        shortLinkMapper.insert(newShortLink("Sync0002", "https://example.com/2", ShortLinkStatus.DISABLED,
                "TRACKING_LINK_DISABLED", null, null, "MARKETING", "200", 2L));
        shortLinkMapper.insert(newShortLink("Other001", "https://example.com/other", ShortLinkStatus.ACTIVE, null,
                null, null, "MARKETING", "201", 0L));

        // Stale syncVersion=1 < current=2 must be ignored
        assertThat(shortLinkMapper.selectShortCodesByBizAndMaxSyncVersion("MARKETING", "200", 1L)).isEmpty();
        assertThat(shortLinkMapper.batchSyncByBiz(
                "MARKETING", "200", ShortLinkStatus.BLOCKED, "CAMPAIGN_BLOCKED",
                false, null, null, 1L
        )).isZero();
        assertThat(shortLinkMapper.selectByShortCode("Sync0001").getStatus()).isEqualTo(ShortLinkStatus.ACTIVE);

        // Newer syncVersion=3 updates both links + validity window
        LocalDateTime newFrom = LocalDateTime.of(2026, 7, 1, 0, 0, 0);
        LocalDateTime newUntil = LocalDateTime.of(2026, 7, 31, 23, 59, 59);
        assertThat(shortLinkMapper.selectShortCodesByBizAndMaxSyncVersion("MARKETING", "200", 3L))
                .containsExactlyInAnyOrder("Sync0001", "Sync0002");
        assertThat(shortLinkMapper.batchSyncByBiz(
                "MARKETING", "200", ShortLinkStatus.ACTIVE, null,
                true, newFrom, newUntil, 3L
        )).isEqualTo(2);
        assertThat(shortLinkMapper.batchUpdateStatusByBizAndShortCodes(
                "MARKETING", "200", 3L, ShortLinkStatus.DISABLED, "TRACKING_LINK_DISABLED",
                List.of("Sync0002")
        )).isEqualTo(1);

        ShortLink synced1 = shortLinkMapper.selectByShortCode("Sync0001");
        assertThat(synced1.getStatus()).isEqualTo(ShortLinkStatus.ACTIVE);
        assertThat(synced1.getValidFrom()).isEqualTo(newFrom);
        assertThat(synced1.getValidUntil()).isEqualTo(newUntil);
        assertThat(synced1.getSyncVersion()).isEqualTo(3L);

        ShortLink synced2 = shortLinkMapper.selectByShortCode("Sync0002");
        assertThat(synced2.getStatus()).isEqualTo(ShortLinkStatus.DISABLED);
        assertThat(synced2.getStatusReason()).isEqualTo("TRACKING_LINK_DISABLED");
        assertThat(synced2.getValidFrom()).isEqualTo(newFrom);
        assertThat(synced2.getSyncVersion()).isEqualTo(3L);

        // Unrelated bizId is untouched
        assertThat(shortLinkMapper.selectByShortCode("Other001").getSyncVersion()).isZero();
    }

    @Test
    void paginatesShortCodesAfterIdInAscendingOrder() {
        ShortLink first = newShortLink("WarmS001", "https://example.com/w1", ShortLinkStatus.ACTIVE, null,
                null, null, "MARKETING", "301", 0L);
        ShortLink second = newShortLink("WarmS002", "https://example.com/w2", ShortLinkStatus.ACTIVE, null,
                null, null, "MARKETING", "301", 0L);
        ShortLink third = newShortLink("WarmS003", "https://example.com/w3", ShortLinkStatus.BLOCKED, "CAMPAIGN_BLOCKED",
                null, null, "OTHER", "999", 0L);
        shortLinkMapper.insert(first);
        shortLinkMapper.insert(second);
        shortLinkMapper.insert(third);

        List<ShortLink> page1 = shortLinkMapper.selectShortCodePageAfterId(0L, 2);
        assertThat(page1).extracting(ShortLink::getId).containsExactly(first.getId(), second.getId());
        assertThat(page1).extracting(ShortLink::getShortCode).containsExactly("WarmS001", "WarmS002");

        List<ShortLink> page2 = shortLinkMapper.selectShortCodePageAfterId(second.getId(), 2);
        assertThat(page2).extracting(ShortLink::getId).containsExactly(third.getId());
        assertThat(page2).extracting(ShortLink::getShortCode).containsExactly("WarmS003");

        assertThat(shortLinkMapper.selectShortCodePageAfterId(third.getId(), 2)).isEmpty();
    }

    private static ShortLink newShortLink(
            String shortCode,
            String targetUrl,
            ShortLinkStatus status,
            String statusReason,
            LocalDateTime validFrom,
            LocalDateTime validUntil,
            String bizType,
            String bizId,
            long syncVersion
    ) {
        ShortLink shortLink = new ShortLink();
        shortLink.setShortCode(shortCode);
        shortLink.setTargetUrl(targetUrl);
        shortLink.setStatus(status);
        shortLink.setStatusReason(statusReason);
        shortLink.setValidFrom(validFrom);
        shortLink.setValidUntil(validUntil);
        shortLink.setAppId("campaign-link");
        shortLink.setBizType(bizType);
        shortLink.setBizId(bizId);
        shortLink.setSyncVersion(syncVersion);
        return shortLink;
    }
}
