package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.event.CampaignRiskControlEvent;
import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationListener;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkStatusUpdatedEvent;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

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

    @Mock
    private RouteCacheInvalidationBroadcaster invalidationBroadcaster;

    private RouteCacheInvalidationListener listener;

    @BeforeEach
    void setUp() {
        listener = new RouteCacheInvalidationListener(
                trackingLinkService,
                redisRouteCache,
                localRouteCache,
                invalidationBroadcaster
        );
    }

    @Test
    void evictsL2ThenL1ThenPublishesPubSubWhenTrackingLinkStatusUpdated() {
        listener.onTrackingLinkStatusUpdated(new TrackingLinkStatusUpdatedEvent(101L, "AbCd1234"));

        InOrder order = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        order.verify(redisRouteCache).evict("AbCd1234");
        order.verify(localRouteCache).evict("AbCd1234");
        order.verify(invalidationBroadcaster).publish(List.of("AbCd1234"));
        verifyNoInteractions(trackingLinkService);
    }

    @Test
    void evictsAllShortCodesFromL2ThenL1ThenBroadcastsWhenCampaignUpdated() {
        List<String> shortCodes = List.of("Code0001", "Code0002");
        when(trackingLinkService.listShortCodesByCampaignId(42L)).thenReturn(shortCodes);

        listener.onCampaignUpdated(new CampaignUpdatedEvent(42L));

        verify(trackingLinkService).listShortCodesByCampaignId(42L);
        InOrder order = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        order.verify(redisRouteCache).evictAll(shortCodes);
        order.verify(localRouteCache).evictAll(shortCodes);
        order.verify(invalidationBroadcaster).publish(shortCodes);
    }

    @Test
    void evictsAllShortCodesFromL2ThenL1ThenBroadcastsOnCampaignBlockAndUnblock() {
        List<String> shortCodes = List.of("Risk0001", "Risk0002");
        when(trackingLinkService.listShortCodesByCampaignId(55L)).thenReturn(shortCodes);

        listener.onCampaignRiskControl(new CampaignRiskControlEvent(55L, true));

        InOrder blockOrder = inOrder(trackingLinkService, redisRouteCache, localRouteCache, invalidationBroadcaster);
        blockOrder.verify(trackingLinkService).listShortCodesByCampaignId(55L);
        blockOrder.verify(redisRouteCache).evictAll(shortCodes);
        blockOrder.verify(localRouteCache).evictAll(shortCodes);
        blockOrder.verify(invalidationBroadcaster).publish(shortCodes);

        listener.onCampaignRiskControl(new CampaignRiskControlEvent(55L, false));

        InOrder unblockOrder = inOrder(trackingLinkService, redisRouteCache, localRouteCache, invalidationBroadcaster);
        unblockOrder.verify(trackingLinkService).listShortCodesByCampaignId(55L);
        unblockOrder.verify(redisRouteCache).evictAll(shortCodes);
        unblockOrder.verify(localRouteCache).evictAll(shortCodes);
        unblockOrder.verify(invalidationBroadcaster).publish(shortCodes);
    }

    @Test
    void skipsEvictAllWhenCampaignHasNoTrackingLinks() {
        when(trackingLinkService.listShortCodesByCampaignId(43L)).thenReturn(List.of());

        listener.onCampaignUpdated(new CampaignUpdatedEvent(43L));

        verify(trackingLinkService).listShortCodesByCampaignId(43L);
        verifyNoInteractions(redisRouteCache, localRouteCache, invalidationBroadcaster);
    }

    @Test
    void continuesRemainingStepsAndSwallowsExceptionsOnPartialFailures() {
        doThrow(new RuntimeException("redis unavailable")).when(redisRouteCache).evict("ErrCode1");
        doThrow(new RuntimeException("pubsub failed")).when(invalidationBroadcaster).publish(List.of("ErrCode1"));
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
        verify(invalidationBroadcaster).publish(codes);
    }

    @Test
    void ignoresNullEvents() {
        listener.onTrackingLinkStatusUpdated(null);
        listener.onCampaignUpdated(null);
        listener.onCampaignRiskControl(null);

        verifyNoInteractions(trackingLinkService, redisRouteCache, localRouteCache, invalidationBroadcaster);
    }
}
