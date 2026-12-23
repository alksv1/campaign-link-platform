package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationListener;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkStatusUpdatedEvent;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteCacheInvalidationListenerTest {

    @Mock
    private TrackingLinkService trackingLinkService;

    @Mock
    private RedisRouteCache redisRouteCache;

    private RouteCacheInvalidationListener listener;

    @BeforeEach
    void setUp() {
        listener = new RouteCacheInvalidationListener(trackingLinkService, redisRouteCache);
    }

    @Test
    void evictsSingleShortCodeWhenTrackingLinkStatusUpdated() {
        listener.onTrackingLinkStatusUpdated(new TrackingLinkStatusUpdatedEvent(101L, "AbCd1234"));

        verify(redisRouteCache).evict("AbCd1234");
        verifyNoInteractions(trackingLinkService);
    }

    @Test
    void evictsAllShortCodesForCampaignWhenCampaignUpdated() {
        List<String> shortCodes = List.of("Code0001", "Code0002");
        when(trackingLinkService.listShortCodesByCampaignId(42L)).thenReturn(shortCodes);

        listener.onCampaignUpdated(new CampaignUpdatedEvent(42L));

        verify(trackingLinkService).listShortCodesByCampaignId(42L);
        verify(redisRouteCache).evictAll(shortCodes);
    }

    @Test
    void skipsEvictAllWhenCampaignHasNoTrackingLinks() {
        when(trackingLinkService.listShortCodesByCampaignId(43L)).thenReturn(List.of());

        listener.onCampaignUpdated(new CampaignUpdatedEvent(43L));

        verify(trackingLinkService).listShortCodesByCampaignId(43L);
        verifyNoInteractions(redisRouteCache);
    }

    @Test
    void swallowsExceptionsFromCacheOrTrackingLinkLookupWithoutPropagating() {
        doThrow(new RuntimeException("redis unavailable")).when(redisRouteCache).evict("ErrCode1");
        assertThatCode(() -> listener.onTrackingLinkStatusUpdated(new TrackingLinkStatusUpdatedEvent(1L, "ErrCode1")))
                .doesNotThrowAnyException();

        when(trackingLinkService.listShortCodesByCampaignId(99L))
                .thenThrow(new RuntimeException("db read timeout"));
        assertThatCode(() -> listener.onCampaignUpdated(new CampaignUpdatedEvent(99L)))
                .doesNotThrowAnyException();

        List<String> codes = List.of("ErrCode2");
        when(trackingLinkService.listShortCodesByCampaignId(100L)).thenReturn(codes);
        doThrow(new RuntimeException("redis batch failure")).when(redisRouteCache).evictAll(codes);
        assertThatCode(() -> listener.onCampaignUpdated(new CampaignUpdatedEvent(100L)))
                .doesNotThrowAnyException();
    }

    @Test
    void ignoresNullEvents() {
        listener.onTrackingLinkStatusUpdated(null);
        listener.onCampaignUpdated(null);

        verifyNoInteractions(trackingLinkService, redisRouteCache);
    }
}
