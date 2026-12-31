package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationListener;
import com.alksv1.campaignlink.risk.event.CampaignRiskControlEvent;
import com.alksv1.campaignlink.risk.service.CampaignBanRegistry;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkStatusUpdatedEvent;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteCacheInvalidationListenerTest {

    @Mock
    private TrackingLinkService trackingLinkService;

    @Mock
    private RedisRouteCache redisRouteCache;

    @Mock
    private LocalRouteCache localRouteCache;

    private RouteCacheInvalidationListener listener;

    @BeforeEach
    void setUp() {
        listener = new RouteCacheInvalidationListener(trackingLinkService, redisRouteCache, localRouteCache);
    }

    @Test
    void evictsL2BeforeL1WhenTrackingLinkStatusUpdated() {
        listener.onTrackingLinkStatusUpdated(new TrackingLinkStatusUpdatedEvent(101L, "AbCd1234"));

        InOrder order = inOrder(redisRouteCache, localRouteCache);
        order.verify(redisRouteCache).evict("AbCd1234");
        order.verify(localRouteCache).evict("AbCd1234");
        verifyNoInteractions(trackingLinkService);
    }

    @Test
    void evictsAllShortCodesFromL2BeforeL1WhenCampaignUpdated() {
        List<String> shortCodes = List.of("Code0001", "Code0002");
        when(trackingLinkService.listShortCodesByCampaignId(42L)).thenReturn(shortCodes);

        listener.onCampaignUpdated(new CampaignUpdatedEvent(42L));

        verify(trackingLinkService).listShortCodesByCampaignId(42L);
        InOrder order = inOrder(redisRouteCache, localRouteCache);
        order.verify(redisRouteCache).evictAll(shortCodes);
        order.verify(localRouteCache).evictAll(shortCodes);
    }

    @Test
    void skipsEvictAllWhenCampaignHasNoTrackingLinks() {
        when(trackingLinkService.listShortCodesByCampaignId(43L)).thenReturn(List.of());

        listener.onCampaignUpdated(new CampaignUpdatedEvent(43L));

        verify(trackingLinkService).listShortCodesByCampaignId(43L);
        verifyNoInteractions(redisRouteCache, localRouteCache);
    }

    @Test
    void stillEvictsL1AndSwallowsExceptionsWhenL2OrLookupFails() {
        doThrow(new RuntimeException("redis unavailable")).when(redisRouteCache).evict("ErrCode1");
        assertThatCode(() -> listener.onTrackingLinkStatusUpdated(new TrackingLinkStatusUpdatedEvent(1L, "ErrCode1")))
                .doesNotThrowAnyException();
        verify(localRouteCache).evict("ErrCode1");

        when(trackingLinkService.listShortCodesByCampaignId(99L))
                .thenThrow(new RuntimeException("db read timeout"));
        assertThatCode(() -> listener.onCampaignUpdated(new CampaignUpdatedEvent(99L)))
                .doesNotThrowAnyException();

        List<String> codes = List.of("ErrCode2");
        when(trackingLinkService.listShortCodesByCampaignId(100L)).thenReturn(codes);
        doThrow(new RuntimeException("redis batch failure")).when(redisRouteCache).evictAll(codes);
        assertThatCode(() -> listener.onCampaignUpdated(new CampaignUpdatedEvent(100L)))
                .doesNotThrowAnyException();
        verify(localRouteCache).evictAll(codes);

        doThrow(new RuntimeException("l1 evict error")).when(localRouteCache).evict("ErrCode3");
        assertThatCode(() -> listener.onTrackingLinkStatusUpdated(new TrackingLinkStatusUpdatedEvent(3L, "ErrCode3")))
                .doesNotThrowAnyException();

        List<String> l1FailCodes = List.of("ErrCode4");
        when(trackingLinkService.listShortCodesByCampaignId(101L)).thenReturn(l1FailCodes);
        doThrow(new RuntimeException("l1 batch error")).when(localRouteCache).evictAll(l1FailCodes);
        assertThatCode(() -> listener.onCampaignUpdated(new CampaignUpdatedEvent(101L)))
                .doesNotThrowAnyException();
    }

    @Test
    void ignoresNullEvents() {
        listener.onTrackingLinkStatusUpdated(null);
        listener.onCampaignUpdated(null);
        listener.onCampaignRiskControl(null);

        verifyNoInteractions(trackingLinkService, redisRouteCache, localRouteCache);
    }

    @Test
    void enforcesOrderedPurgeAndHotkeyDemotionOnCampaignRiskControlBlockAndUnblock() {
        CampaignBanRegistry banRegistry = org.mockito.Mockito.mock(CampaignBanRegistry.class);
        HotkeyPromotionManager promotionManager = org.mockito.Mockito.mock(HotkeyPromotionManager.class);
        RouteCacheInvalidationListener riskListener = new RouteCacheInvalidationListener(
                trackingLinkService,
                redisRouteCache,
                localRouteCache,
                banRegistry,
                promotionManager
        );

        List<String> shortCodes = List.of("Risk0001", "Risk0002");
        Instant now = Instant.parse("2026-06-15T04:00:00Z");
        when(trackingLinkService.listShortCodesByCampaignId(55L)).thenReturn(shortCodes);

        riskListener.onCampaignRiskControl(new CampaignRiskControlEvent(55L, true, 1L, "fraud", now));

        InOrder blockOrder = inOrder(banRegistry, trackingLinkService, redisRouteCache, localRouteCache, promotionManager);
        blockOrder.verify(banRegistry).recordBlock(55L, 1L, "fraud", now);
        blockOrder.verify(trackingLinkService).listShortCodesByCampaignId(55L);
        blockOrder.verify(banRegistry).registerBlockedShortCodes(55L, shortCodes);
        blockOrder.verify(redisRouteCache).evictAll(shortCodes);
        blockOrder.verify(localRouteCache).evictAll(shortCodes);
        blockOrder.verify(promotionManager).suppressAll(shortCodes);
        blockOrder.verify(promotionManager).evictAll(shortCodes);

        riskListener.onCampaignRiskControl(new CampaignRiskControlEvent(55L, false, 2L, null, now.plusSeconds(10)));

        InOrder unblockOrder = inOrder(banRegistry, trackingLinkService, promotionManager, redisRouteCache, localRouteCache);
        unblockOrder.verify(banRegistry).recordUnblock(55L, 2L, now.plusSeconds(10));
        unblockOrder.verify(trackingLinkService).listShortCodesByCampaignId(55L);
        unblockOrder.verify(banRegistry).clearBlockedShortCodes(shortCodes);
        unblockOrder.verify(promotionManager).unsuppressAll(shortCodes);
        unblockOrder.verify(redisRouteCache).evictAll(shortCodes);
        unblockOrder.verify(localRouteCache).evictAll(shortCodes);
    }
}
