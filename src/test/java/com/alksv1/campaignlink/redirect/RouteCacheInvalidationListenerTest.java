package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.event.CampaignRiskControlEvent;
import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationListener;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkStatusUpdatedEvent;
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

@ExtendWith(MockitoExtension.class)
class RouteCacheInvalidationListenerTest {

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
    }

    @Test
    void evictsAllShortCodesFromL2ThenL1ThenBroadcastsWhenCampaignUpdated() {
        List<String> shortCodes = List.of("Code0001", "Code0002");

        listener.onCampaignUpdated(new CampaignUpdatedEvent(42L, shortCodes));

        InOrder order = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        order.verify(redisRouteCache).evictAll(shortCodes);
        order.verify(localRouteCache).evictAll(shortCodes);
        order.verify(invalidationBroadcaster).publish(shortCodes);
    }

    @Test
    void evictsAllShortCodesFromL2ThenL1ThenBroadcastsOnCampaignBlockAndUnblock() {
        List<String> shortCodes = List.of("Risk0001", "Risk0002");

        listener.onCampaignRiskControl(new CampaignRiskControlEvent(55L, true, shortCodes));

        InOrder blockOrder = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        blockOrder.verify(redisRouteCache).evictAll(shortCodes);
        blockOrder.verify(localRouteCache).evictAll(shortCodes);
        blockOrder.verify(invalidationBroadcaster).publish(shortCodes);

        listener.onCampaignRiskControl(new CampaignRiskControlEvent(55L, false, shortCodes));

        InOrder unblockOrder = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        unblockOrder.verify(redisRouteCache).evictAll(shortCodes);
        unblockOrder.verify(localRouteCache).evictAll(shortCodes);
        unblockOrder.verify(invalidationBroadcaster).publish(shortCodes);
    }

    @Test
    void skipsEvictAllWhenCampaignHasNoTrackingLinks() {
        listener.onCampaignUpdated(new CampaignUpdatedEvent(43L, List.of()));
        listener.onCampaignRiskControl(new CampaignRiskControlEvent(43L, true, null));

        verifyNoInteractions(redisRouteCache, localRouteCache, invalidationBroadcaster);
    }

    @Test
    void continuesRemainingStepsAndSwallowsExceptionsOnPartialFailures() {
        doThrow(new RuntimeException("redis unavailable")).when(redisRouteCache).evict("ErrCode1");
        doThrow(new RuntimeException("pubsub failed")).when(invalidationBroadcaster).publish(List.of("ErrCode1"));
        assertThatCode(() -> listener.onTrackingLinkStatusUpdated(new TrackingLinkStatusUpdatedEvent(1L, "ErrCode1")))
                .doesNotThrowAnyException();
        verify(localRouteCache).evict("ErrCode1");

        List<String> codes = List.of("ErrCode2");
        doThrow(new RuntimeException("redis batch failure")).when(redisRouteCache).evictAll(codes);
        assertThatCode(() -> listener.onCampaignUpdated(new CampaignUpdatedEvent(100L, codes)))
                .doesNotThrowAnyException();
        verify(localRouteCache).evictAll(codes);
        verify(invalidationBroadcaster).publish(codes);
    }

    @Test
    void ignoresNullEvents() {
        listener.onTrackingLinkStatusUpdated(null);
        listener.onCampaignUpdated(null);
        listener.onCampaignRiskControl(null);

        verifyNoInteractions(redisRouteCache, localRouteCache, invalidationBroadcaster);
    }
}
