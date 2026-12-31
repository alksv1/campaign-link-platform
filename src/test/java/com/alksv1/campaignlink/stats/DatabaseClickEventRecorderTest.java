package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.entity.ClickEvent;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.service.impl.DatabaseClickEventRecorder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DatabaseClickEventRecorderTest {

    @Mock
    private ClickEventMapper clickEventMapper;

    private SimpleMeterRegistry meterRegistry;
    private DatabaseClickEventRecorder recorder;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        recorder = new DatabaseClickEventRecorder(clickEventMapper, meterRegistry);
    }

    @Test
    void recordsClickEventWithExpectedFields() {
        LocalDateTime clickedAt = LocalDateTime.of(2026, 6, 15, 10, 0, 0);
        ClickEventRecordCommand command = new ClickEventRecordCommand(
                10L,
                20L,
                "AbCd1234",
                "wechat",
                "https://ref.example.com/page",
                "Mozilla/5.0 (Windows NT 10.0)",
                "198.51.100.42",
                clickedAt
        );

        recorder.record(command);

        ArgumentCaptor<ClickEvent> captor = ArgumentCaptor.forClass(ClickEvent.class);
        verify(clickEventMapper).insert(captor.capture());

        ClickEvent captured = captor.getValue();
        assertThat(captured.getCampaignId()).isEqualTo(10L);
        assertThat(captured.getTrackingLinkId()).isEqualTo(20L);
        assertThat(captured.getShortCode()).isEqualTo("AbCd1234");
        assertThat(captured.getChannel()).isEqualTo("wechat");
        assertThat(captured.getReferer()).isEqualTo("https://ref.example.com/page");
        assertThat(captured.getUserAgent()).isEqualTo("Mozilla/5.0 (Windows NT 10.0)");
        assertThat(captured.getClientIp()).isEqualTo("198.51.100.42");
        assertThat(captured.getClickedAt()).isEqualTo(clickedAt);
        assertThat(meterRegistry.get("campaignlink.click.record.failed").counter().count()).isZero();
    }

    @Test
    void truncatesOverlengthRefererUserAgentAndClientIpSafely() {
        String longReferer = "https://example.com/" + "r".repeat(600);
        String longUserAgent = "a".repeat(DatabaseClickEventRecorder.MAX_USER_AGENT_LENGTH - 1) + "\uD83D\uDE00tail";
        String longClientIp = "1".repeat(100);

        ClickEventRecordCommand command = new ClickEventRecordCommand(
                1L,
                2L,
                "Trunc001",
                "douyin",
                longReferer,
                longUserAgent,
                longClientIp
        );

        recorder.record(command);

        ArgumentCaptor<ClickEvent> captor = ArgumentCaptor.forClass(ClickEvent.class);
        verify(clickEventMapper).insert(captor.capture());

        ClickEvent captured = captor.getValue();
        assertThat(captured.getReferer())
                .hasSize(DatabaseClickEventRecorder.MAX_REFERER_LENGTH)
                .isEqualTo(longReferer.substring(0, DatabaseClickEventRecorder.MAX_REFERER_LENGTH));
        assertThat(captured.getUserAgent())
                .hasSize(DatabaseClickEventRecorder.MAX_USER_AGENT_LENGTH - 1)
                .isEqualTo("a".repeat(DatabaseClickEventRecorder.MAX_USER_AGENT_LENGTH - 1));
        assertThat(captured.getClientIp())
                .hasSize(DatabaseClickEventRecorder.MAX_CLIENT_IP_LENGTH)
                .isEqualTo("1".repeat(DatabaseClickEventRecorder.MAX_CLIENT_IP_LENGTH));
        assertThat(captured.getClickedAt()).isNull();
        assertThat(meterRegistry.get("campaignlink.click.record.failed").counter().count()).isZero();
    }

    @Test
    void swallowsMapperExceptionsWithoutPropagatingToCaller() {
        when(clickEventMapper.insert(any(ClickEvent.class)))
                .thenThrow(new DataAccessResourceFailureException("Simulated MySQL outage"));

        ClickEventRecordCommand command = new ClickEventRecordCommand(
                1L,
                2L,
                "Fail0001",
                "weibo",
                null,
                null,
                null
        );

        assertThatCode(() -> recorder.record(command)).doesNotThrowAnyException();
        verify(clickEventMapper).insert(any(ClickEvent.class));
        assertThat(meterRegistry.get("campaignlink.click.record.failed").counter().count()).isEqualTo(1.0);
    }

    @Test
    void ignoresNullCommandWithoutThrowing() {
        assertThatCode(() -> recorder.record(null)).doesNotThrowAnyException();
        verifyNoInteractions(clickEventMapper);
        assertThat(meterRegistry.get("campaignlink.click.record.failed").counter().count()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {" wechat", "wechat ", "  wechat  ", "\t wechat \r\n"})
    void trimsLeadingAndTrailingWhitespaceFromChannel(String rawChannel) {
        ClickEventRecordCommand command = new ClickEventRecordCommand(
                10L,
                20L,
                "Trim0001",
                rawChannel,
                null,
                null,
                null
        );

        recorder.record(command);

        ArgumentCaptor<ClickEvent> captor = ArgumentCaptor.forClass(ClickEvent.class);
        verify(clickEventMapper).insert(captor.capture());
        assertThat(captor.getValue().getChannel()).isEqualTo("wechat");
        assertThat(meterRegistry.get("campaignlink.click.record.failed").counter().count()).isZero();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t\n  "})
    void normalizesNullAndBlankChannelToEmptyString(String rawChannel) {
        ClickEventRecordCommand command = new ClickEventRecordCommand(
                10L,
                20L,
                "Blank001",
                rawChannel,
                null,
                null,
                null
        );

        recorder.record(command);

        ArgumentCaptor<ClickEvent> captor = ArgumentCaptor.forClass(ClickEvent.class);
        verify(clickEventMapper).insert(captor.capture());
        assertThat(captor.getValue().getChannel()).isEqualTo("");
        assertThat(meterRegistry.get("campaignlink.click.record.failed").counter().count()).isZero();
    }

    @Test
    void trimsBeforeTruncatingOverlengthChannelSafely() {
        String paddedExactMax = "   " + "a".repeat(DatabaseClickEventRecorder.MAX_CHANNEL_LENGTH) + "   ";
        String overlengthWithSurrogate = "  " + "c".repeat(DatabaseClickEventRecorder.MAX_CHANNEL_LENGTH - 1)
                + "\uD83D\uDE00tail  ";
        String overlengthWithSpaceAtBoundary = "  " + "b".repeat(DatabaseClickEventRecorder.MAX_CHANNEL_LENGTH - 1)
                + " tail";

        recorder.record(new ClickEventRecordCommand(1L, 2L, "ChanMax1", paddedExactMax, null, null, null));
        recorder.record(new ClickEventRecordCommand(1L, 2L, "ChanMax2", overlengthWithSurrogate, null, null, null));
        recorder.record(new ClickEventRecordCommand(1L, 2L, "ChanMax3", overlengthWithSpaceAtBoundary, null, null, null));

        ArgumentCaptor<ClickEvent> captor = ArgumentCaptor.forClass(ClickEvent.class);
        verify(clickEventMapper, times(3)).insert(captor.capture());

        assertThat(captor.getAllValues().get(0).getChannel())
                .hasSize(DatabaseClickEventRecorder.MAX_CHANNEL_LENGTH)
                .isEqualTo("a".repeat(DatabaseClickEventRecorder.MAX_CHANNEL_LENGTH));
        assertThat(captor.getAllValues().get(1).getChannel())
                .hasSize(DatabaseClickEventRecorder.MAX_CHANNEL_LENGTH - 1)
                .isEqualTo("c".repeat(DatabaseClickEventRecorder.MAX_CHANNEL_LENGTH - 1));
        assertThat(captor.getAllValues().get(2).getChannel())
                .hasSize(DatabaseClickEventRecorder.MAX_CHANNEL_LENGTH - 1)
                .isEqualTo("b".repeat(DatabaseClickEventRecorder.MAX_CHANNEL_LENGTH - 1));
    }
}
