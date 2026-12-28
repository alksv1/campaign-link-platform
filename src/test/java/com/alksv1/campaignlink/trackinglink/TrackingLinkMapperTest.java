package com.alksv1.campaignlink.trackinglink;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:tracking_link_mapper;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@Transactional
class TrackingLinkMapperTest {

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void insertsAndQueriesByIdShortCodeAndCampaignId() {
        long campaignId = createCampaign("春季投放");

        TrackingLink activeLink = new TrackingLink();
        activeLink.setCampaignId(campaignId);
        activeLink.setChannel("wechat");
        activeLink.setShortCode("AbCd1234");
        activeLink.setTargetUrl("https://example.com/spring/wechat");
        activeLink.setStatus("ACTIVE");

        assertThat(trackingLinkMapper.insert(activeLink)).isEqualTo(1);
        assertThat(activeLink.getId()).isPositive();

        TrackingLink draftLink = new TrackingLink();
        draftLink.setCampaignId(campaignId);
        draftLink.setChannel("wechat");
        draftLink.setShortCode("abcd1234");
        draftLink.setTargetUrl("https://example.com/spring/wechat-2");

        assertThat(trackingLinkMapper.insert(draftLink)).isEqualTo(1);
        assertThat(draftLink.getId()).isPositive().isNotEqualTo(activeLink.getId());

        TrackingLink byId = trackingLinkMapper.selectById(activeLink.getId());
        assertThat(byId).isNotNull();
        assertThat(byId.getCampaignId()).isEqualTo(campaignId);
        assertThat(byId.getChannel()).isEqualTo("wechat");
        assertThat(byId.getShortCode()).isEqualTo("AbCd1234");
        assertThat(byId.getTargetUrl()).isEqualTo("https://example.com/spring/wechat");
        assertThat(byId.getStatus()).isEqualTo("ACTIVE");
        assertThat(byId.getCreatedAt()).isNotNull();
        assertThat(byId.getUpdatedAt()).isNotNull();

        TrackingLink byShortCode = trackingLinkMapper.selectByShortCode("abcd1234");
        assertThat(byShortCode).isNotNull();
        assertThat(byShortCode.getId()).isEqualTo(draftLink.getId());
        assertThat(byShortCode.getStatus()).isEqualTo("DRAFT");

        assertThat(trackingLinkMapper.selectById(-1L)).isNull();
        assertThat(trackingLinkMapper.selectByShortCode("Missing1")).isNull();

        List<TrackingLink> byCampaign = trackingLinkMapper.selectPageByCampaignId(campaignId, 20, 0);
        assertThat(byCampaign)
                .extracting(TrackingLink::getId)
                .containsExactly(draftLink.getId(), activeLink.getId());
        assertThat(trackingLinkMapper.countByCampaignId(campaignId)).isEqualTo(2L);
    }

    @Test
    void paginatesAndCountsTrackingLinksByCampaignIdOrderedByIdDesc() {
        long campaignA = createCampaign("分页活动A");
        long campaignB = createCampaign("分页活动B");

        long a1 = insertLink(campaignA, "wechat", "PageA001");
        long a2 = insertLink(campaignA, "douyin", "PageA002");
        insertLink(campaignB, "weibo", "PageB001");
        long a3 = insertLink(campaignA, "wechat", "PageA003");
        long a4 = insertLink(campaignA, "xiaohongshu", "PageA004");
        insertLink(campaignB, "weibo", "PageB002");
        long a5 = insertLink(campaignA, "wechat", "PageA005");

        assertThat(trackingLinkMapper.countByCampaignId(campaignA)).isEqualTo(5L);
        assertThat(trackingLinkMapper.countByCampaignId(campaignB)).isEqualTo(2L);
        assertThat(trackingLinkMapper.countByCampaignId(999_999L)).isEqualTo(0L);

        assertThat(trackingLinkMapper.selectPageByCampaignId(campaignA, 2, 0))
                .extracting(TrackingLink::getId)
                .containsExactly(a5, a4);
        assertThat(trackingLinkMapper.selectPageByCampaignId(campaignA, 2, 2))
                .extracting(TrackingLink::getId)
                .containsExactly(a3, a2);
        assertThat(trackingLinkMapper.selectPageByCampaignId(campaignA, 2, 4))
                .extracting(TrackingLink::getId)
                .containsExactly(a1);
        assertThat(trackingLinkMapper.selectPageByCampaignId(campaignA, 2, 6)).isEmpty();
    }

    @Test
    void enforcesUniqueShortCodeConstraint() {
        long campaignId = createCampaign("唯一短码校验");

        TrackingLink first = new TrackingLink();
        first.setCampaignId(campaignId);
        first.setChannel("douyin");
        first.setShortCode("DupCode1");
        first.setTargetUrl("https://example.com/first");
        assertThat(trackingLinkMapper.insert(first)).isEqualTo(1);

        TrackingLink duplicate = new TrackingLink();
        duplicate.setCampaignId(campaignId);
        duplicate.setChannel("weibo");
        duplicate.setShortCode("DupCode1");
        duplicate.setTargetUrl("https://example.com/second");

        assertThatThrownBy(() -> trackingLinkMapper.insert(duplicate))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void enforcesCampaignForeignKeyConstraint() {
        TrackingLink orphan = new TrackingLink();
        orphan.setCampaignId(999_999L);
        orphan.setChannel("wechat");
        orphan.setShortCode("FkTest01");
        orphan.setTargetUrl("https://example.com/orphan");

        assertThatThrownBy(() -> trackingLinkMapper.insert(orphan))
                .isInstanceOf(DataIntegrityViolationException.class)
                .isNotInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void updatesStatusAndUpdatedAtById() {
        long campaignId = createCampaign("状态更新校验");

        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel("wechat");
        link.setShortCode("StatUp01");
        link.setTargetUrl("https://example.com/status-update");
        assertThat(trackingLinkMapper.insert(link)).isEqualTo(1);

        LocalDateTime earlier = LocalDateTime.of(2020, 1, 1, 0, 0, 0);
        jdbc.update("UPDATE tracking_link SET updated_at = ? WHERE id = ?", earlier, link.getId());

        assertThat(trackingLinkMapper.updateStatusById(link.getId(), "ACTIVE")).isEqualTo(1);

        TrackingLink updated = trackingLinkMapper.selectById(link.getId());
        assertThat(updated).isNotNull();
        assertThat(updated.getStatus()).isEqualTo("ACTIVE");
        assertThat(updated.getUpdatedAt()).isAfter(earlier);

        assertThat(trackingLinkMapper.updateStatusById(999_999L, "PAUSED")).isEqualTo(0);
    }

    @Test
    void selectsShortCodesByCampaignIdOnlyForTargetCampaign() {
        long campaignA = createCampaign("批量失效活动A");
        long campaignB = createCampaign("批量失效活动B");
        long emptyCampaign = createCampaign("无短链活动");

        insertLink(campaignA, "wechat", "InvA0001");
        insertLink(campaignA, "douyin", "InvA0002");
        insertLink(campaignB, "weibo", "InvB0001");

        assertThat(trackingLinkMapper.selectShortCodesByCampaignId(campaignA))
                .containsExactlyInAnyOrder("InvA0001", "InvA0002");
        assertThat(trackingLinkMapper.selectShortCodesByCampaignId(campaignB))
                .containsExactly("InvB0001");
        assertThat(trackingLinkMapper.selectShortCodesByCampaignId(emptyCampaign)).isEmpty();
        assertThat(trackingLinkMapper.selectShortCodesByCampaignId(999_999L)).isEmpty();
    }

    @Test
    void paginatesShortCodesAfterIdInAscendingIdOrder() {
        long campaignA = createCampaign("布隆预热活动A");
        long campaignB = createCampaign("布隆预热活动B");

        long id1 = insertLink(campaignA, "wechat", "WarmA001");
        long id2 = insertLink(campaignA, "douyin", "WarmA002");
        long id3 = insertLink(campaignB, "weibo", "WarmB001");

        List<TrackingLink> page1 = trackingLinkMapper.selectShortCodePageAfterId(0L, 2);
        assertThat(page1).extracting(TrackingLink::getId).containsExactly(id1, id2);
        assertThat(page1).extracting(TrackingLink::getShortCode).containsExactly("WarmA001", "WarmA002");

        List<TrackingLink> page2 = trackingLinkMapper.selectShortCodePageAfterId(id2, 2);
        assertThat(page2).extracting(TrackingLink::getId).containsExactly(id3);
        assertThat(page2).extracting(TrackingLink::getShortCode).containsExactly("WarmB001");

        List<TrackingLink> page3 = trackingLinkMapper.selectShortCodePageAfterId(id3, 2);
        assertThat(page3).isEmpty();
    }

    private long createCampaign(String name) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private long insertLink(long campaignId, String channel, String shortCode) {
        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl("https://example.com/" + shortCode);
        trackingLinkMapper.insert(link);
        return link.getId();
    }
}
