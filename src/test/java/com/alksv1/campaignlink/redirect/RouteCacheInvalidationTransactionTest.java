package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkStatusUpdateRequest;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:route_cache_invalidation_tx;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
class RouteCacheInvalidationTransactionTest {

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private CampaignService campaignService;

    @Autowired
    private TrackingLinkService trackingLinkService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private RedisRouteCache redisRouteCache;

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM tracking_link");
        jdbcTemplate.update("DELETE FROM campaign");
    }

    @Test
    void evictsSingleShortCodeOnlyAfterTrackingLinkStatusTransactionCommits() {
        long campaignId = insertCampaign("短链提交失效活动", "ACTIVE");
        long linkId = insertTrackingLink(campaignId, "wechat", "TxLink01", "ACTIVE");

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.executeWithoutResult(status -> {
            trackingLinkService.updateStatus(linkId, new TrackingLinkStatusUpdateRequest("DISABLED"));
            // 事务尚未提交前，绝不能提前删除缓存，避免并发读回源旧值造成脏回填
            verifyNoInteractions(redisRouteCache);
        });

        verify(redisRouteCache).evict("TxLink01");
        assertThat(trackingLinkService.getById(linkId).status()).isEqualTo("DISABLED");
    }

    @Test
    void doesNotEvictCacheWhenTrackingLinkStatusTransactionRollsBack() {
        long campaignId = insertCampaign("短链回滚不失效活动", "ACTIVE");
        long linkId = insertTrackingLink(campaignId, "douyin", "RbLink01", "ACTIVE");

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            trackingLinkService.updateStatus(linkId, new TrackingLinkStatusUpdateRequest("DISABLED"));
            throw new IllegalStateException("simulate rollback after status update");
        })).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(redisRouteCache);
        assertThat(trackingLinkService.getById(linkId).status()).isEqualTo("ACTIVE");
    }

    @Test
    @SuppressWarnings("unchecked")
    void evictsAllCampaignShortCodesOnlyAfterCampaignUpdateTransactionCommits() {
        long targetCampaignId = insertCampaign("活动提交批量失效", "ACTIVE");
        insertTrackingLink(targetCampaignId, "wechat", "TxCamp01", "ACTIVE");
        insertTrackingLink(targetCampaignId, "douyin", "TxCamp02", "ACTIVE");

        long otherCampaignId = insertCampaign("其他无关活动", "ACTIVE");
        insertTrackingLink(otherCampaignId, "weibo", "Other001", "ACTIVE");

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.executeWithoutResult(status -> {
            campaignService.update(targetCampaignId, new CampaignUpdateRequest("活动提交批量失效", "PAUSED", null, null));
            // 事务未提交前不应触发批量删缓存
            verifyNoInteractions(redisRouteCache);
        });

        // 连续第二次提交更新，同时验证 AFTER_COMMIT 内查询短码后不会残留 MyBatis 事务资源
        campaignService.update(targetCampaignId, new CampaignUpdateRequest("活动再次更新", "ACTIVE", null, null));

        ArgumentCaptor<Collection<String>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(redisRouteCache, times(2)).evictAll(captor.capture());
        assertThat(captor.getAllValues().get(0)).containsExactlyInAnyOrder("TxCamp01", "TxCamp02");
        assertThat(captor.getAllValues().get(1)).containsExactlyInAnyOrder("TxCamp01", "TxCamp02");
        assertThat(campaignService.getById(targetCampaignId).status()).isEqualTo("ACTIVE");
    }

    @Test
    void doesNotEvictCacheWhenCampaignUpdateTransactionRollsBack() {
        long campaignId = insertCampaign("活动回滚不失效", "ACTIVE");
        insertTrackingLink(campaignId, "wechat", "RbCamp01", "ACTIVE");

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            campaignService.update(campaignId, new CampaignUpdateRequest("活动回滚不失效", "PAUSED", null, null));
            throw new IllegalStateException("simulate rollback after campaign update");
        })).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(redisRouteCache);
        assertThat(campaignService.getById(campaignId).status()).isEqualTo("ACTIVE");
    }

    @Test
    void doesNotInvokeEvictAllWhenUpdatedCampaignHasNoTrackingLinks() {
        long emptyCampaignId = insertCampaign("无短链活动更新", "DRAFT");

        campaignService.update(emptyCampaignId, new CampaignUpdateRequest("无短链活动更新", "ACTIVE", null, null));

        verifyNoInteractions(redisRouteCache);
        assertThat(campaignService.getById(emptyCampaignId).status()).isEqualTo("ACTIVE");
    }

    @Test
    void doesNotFailCommittedWriteWhenCacheEvictionThrows() {
        long campaignId = insertCampaign("缓存失效异常兜底活动", "ACTIVE");
        long linkId = insertTrackingLink(campaignId, "wechat", "FailEv01", "ACTIVE");
        doThrow(new RuntimeException("simulated redis outage")).when(redisRouteCache).evict("FailEv01");

        TrackingLinkResponse updated = trackingLinkService.updateStatus(
                linkId,
                new TrackingLinkStatusUpdateRequest("DISABLED")
        );

        assertThat(updated.status()).isEqualTo("DISABLED");
        assertThat(trackingLinkService.getById(linkId).status()).isEqualTo("DISABLED");
        verify(redisRouteCache).evict("FailEv01");
        verify(redisRouteCache, times(0)).evictAll(anyCollection());
    }

    private long insertCampaign(String name, String status) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private long insertTrackingLink(long campaignId, String channel, String shortCode, String status) {
        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl("https://example.com/" + shortCode);
        link.setStatus(status);
        trackingLinkMapper.insert(link);
        return link.getId();
    }
}
