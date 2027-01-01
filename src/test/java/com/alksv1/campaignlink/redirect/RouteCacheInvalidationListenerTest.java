package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationListener;
import com.alksv1.campaignlink.shortlink.event.ShortLinkBatchSyncedEvent;
import com.alksv1.campaignlink.shortlink.event.ShortLinkStatusUpdatedEvent;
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
    void evictsL2ThenL1ThenPublishesPubSubWhenShortLinkStatusUpdated() {
        listener.onShortLinkStatusUpdated(new ShortLinkStatusUpdatedEvent("AbCd1234"));

        InOrder order = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        order.verify(redisRouteCache).evict("AbCd1234");
        order.verify(localRouteCache).evict("AbCd1234");
        order.verify(invalidationBroadcaster).publish(List.of("AbCd1234"));
    }

    @Test
    void evictsAllShortCodesFromL2ThenL1ThenBroadcastsWhenBatchSynced() {
        List<String> shortCodes = List.of("Code0001", "Code0002");

        listener.onShortLinkBatchSynced(new ShortLinkBatchSyncedEvent("MARKETING", "42", shortCodes, "campaign_updated"));

        InOrder order = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        order.verify(redisRouteCache).evictAll(shortCodes);
        order.verify(localRouteCache).evictAll(shortCodes);
        order.verify(invalidationBroadcaster).publish(shortCodes);
    }

    @Test
    void evictsAllShortCodesFromL2ThenL1ThenBroadcastsOnBlockAndUnblockSync() {
        List<String> shortCodes = List.of("Risk0001", "Risk0002");

        listener.onShortLinkBatchSynced(new ShortLinkBatchSyncedEvent("MARKETING", "55", shortCodes, "campaign_blocked"));

        InOrder blockOrder = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        blockOrder.verify(redisRouteCache).evictAll(shortCodes);
        blockOrder.verify(localRouteCache).evictAll(shortCodes);
        blockOrder.verify(invalidationBroadcaster).publish(shortCodes);

        listener.onShortLinkBatchSynced(new ShortLinkBatchSyncedEvent("MARKETING", "55", shortCodes, "campaign_unblocked"));

        InOrder unblockOrder = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        unblockOrder.verify(redisRouteCache).evictAll(shortCodes);
        unblockOrder.verify(localRouteCache).evictAll(shortCodes);
        unblockOrder.verify(invalidationBroadcaster).publish(shortCodes);
    }

    @Test
    void skipsEvictAllWhenBatchEventHasNoShortCodes() {
        listener.onShortLinkBatchSynced(new ShortLinkBatchSyncedEvent("MARKETING", "43", List.of(), "campaign_updated"));
        listener.onShortLinkBatchSynced(new ShortLinkBatchSyncedEvent("MARKETING", "43", null, "campaign_blocked"));

        verifyNoInteractions(redisRouteCache, localRouteCache, invalidationBroadcaster);
    }

    @Test
    void continuesRemainingStepsAndSwallowsExceptionsOnPartialFailures() {
        doThrow(new RuntimeException("redis unavailable")).when(redisRouteCache).evict("ErrCode1");
        doThrow(new RuntimeException("pubsub failed")).when(invalidationBroadcaster).publish(List.of("ErrCode1"));
        assertThatCode(() -> listener.onShortLinkStatusUpdated(new ShortLinkStatusUpdatedEvent("ErrCode1")))
                .doesNotThrowAnyException();
        verify(localRouteCache).evict("ErrCode1");

        List<String> codes = List.of("ErrCode2");
        doThrow(new RuntimeException("redis batch failure")).when(redisRouteCache).evictAll(codes);
        assertThatCode(() -> listener.onShortLinkBatchSynced(
                new ShortLinkBatchSyncedEvent("MARKETING", "100", codes, "campaign_updated")
        )).doesNotThrowAnyException();
        verify(localRouteCache).evictAll(codes);
        verify(invalidationBroadcaster).publish(codes);
    }

    @Test
    void ignoresNullAndBlankEvents() {
        listener.onShortLinkStatusUpdated(null);
        listener.onShortLinkStatusUpdated(new ShortLinkStatusUpdatedEvent("   "));
        listener.onShortLinkBatchSynced(null);

        verifyNoInteractions(redisRouteCache, localRouteCache, invalidationBroadcaster);
    }
}
