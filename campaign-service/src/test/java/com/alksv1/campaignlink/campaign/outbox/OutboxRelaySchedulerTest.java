package com.alksv1.campaignlink.campaign.outbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxRelaySchedulerTest {
    @Test
    void gaugesReadCachedValuesWithoutExecutingSqlOnScrape() {
        var mapper = mock(OutboxMapper.class);
        var publisher = mock(PolicyPublisher.class);
        var txManager = mock(PlatformTransactionManager.class);
        var metrics = new SimpleMeterRegistry();
        var clock = Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC);

        var scheduler = new OutboxRelayScheduler(mapper, clock, JsonMapper.builder().build(), publisher, txManager, metrics);

        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isZero();
        assertThat(metrics.get("campaign.outbox.dead").gauge().value()).isZero();
        verify(mapper, never()).count(anyString());

        when(mapper.count("PENDING")).thenReturn(5L);
        when(mapper.count("DEAD")).thenReturn(2L);
        scheduler.refreshCounts();

        for (int i = 0; i < 3; i++) {
            assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(5.0);
            assertThat(metrics.get("campaign.outbox.dead").gauge().value()).isEqualTo(2.0);
        }
        verify(mapper, times(1)).count("PENDING");
        verify(mapper, times(1)).count("DEAD");
    }

    @Test
    void pollRefreshesCountsAndRefreshFailurePreservesLastKnownValues() {
        var mapper = mock(OutboxMapper.class);
        var publisher = mock(PolicyPublisher.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(mapper.lockDue(isNull(), any(), eq(1))).thenReturn(List.of());
        when(mapper.count("PENDING")).thenReturn(3L);
        when(mapper.count("DEAD")).thenReturn(1L);

        var metrics = new SimpleMeterRegistry();
        var clock = Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC);
        var scheduler = new OutboxRelayScheduler(mapper, clock, JsonMapper.builder().build(), publisher, txManager, metrics);

        scheduler.poll();
        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(3.0);
        assertThat(metrics.get("campaign.outbox.dead").gauge().value()).isEqualTo(1.0);

        when(mapper.count("PENDING")).thenThrow(new DataAccessResourceFailureException("db offline"));
        scheduler.refreshCounts();
        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(3.0);
        assertThat(metrics.get("campaign.outbox.dead").gauge().value()).isEqualTo(1.0);
    }
}
