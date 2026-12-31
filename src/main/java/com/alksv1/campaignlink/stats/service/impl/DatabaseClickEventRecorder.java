package com.alksv1.campaignlink.stats.service.impl;

import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.entity.ClickEvent;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.service.ClickEventRecorder;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(prefix = "campaign-link.stats.async", name = "enabled", havingValue = "false")
public class DatabaseClickEventRecorder implements ClickEventRecorder {

    public static final int MAX_CHANNEL_LENGTH = ClickStatsBucket.MAX_CHANNEL_LENGTH;
    public static final int MAX_REFERER_LENGTH = 512;
    public static final int MAX_USER_AGENT_LENGTH = 512;
    public static final int MAX_CLIENT_IP_LENGTH = 64;
    public static final String CLICK_RECORD_FAILED_METRIC = "campaignlink.click.record.failed";

    private static final Logger log = LoggerFactory.getLogger(DatabaseClickEventRecorder.class);

    private final ClickEventMapper clickEventMapper;
    private final Counter failedCounter;

    public DatabaseClickEventRecorder(ClickEventMapper clickEventMapper, MeterRegistry meterRegistry) {
        this.clickEventMapper = clickEventMapper;
        this.failedCounter = Counter.builder(CLICK_RECORD_FAILED_METRIC)
                .description("Number of failed click event database record attempts")
                .register(meterRegistry);
    }

    @Override
    public void record(ClickEventRecordCommand command) {
        if (command == null) {
            log.warn("忽略空的点击事件记录命令");
            return;
        }
        String normalizedChannel = normalizeChannel(command.channel());
        ClickEvent event = new ClickEvent();
        event.setCampaignId(command.campaignId());
        event.setTrackingLinkId(command.trackingLinkId());
        event.setShortCode(command.shortCode());
        event.setChannel(normalizedChannel);
        event.setReferer(truncate(command.referer(), MAX_REFERER_LENGTH));
        event.setUserAgent(truncate(command.userAgent(), MAX_USER_AGENT_LENGTH));
        event.setClientIp(truncate(command.clientIp(), MAX_CLIENT_IP_LENGTH));
        event.setClickedAt(command.clickedAt());
        try {
            clickEventMapper.insert(event);
        } catch (Exception exception) {
            failedCounter.increment();
            log.warn(
                    "记录点击事件失败，已忽略以免阻塞调用方: campaignId={}, trackingLinkId={}, shortCode={}, channel={}",
                    command.campaignId(),
                    command.trackingLinkId(),
                    command.shortCode(),
                    normalizedChannel,
                    exception
            );
        }
    }

    private static String normalizeChannel(String rawChannel) {
        if (rawChannel == null || rawChannel.isBlank()) {
            return "";
        }
        return truncate(rawChannel.trim(), MAX_CHANNEL_LENGTH).trim();
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        int endIndex = maxLength;
        if (Character.isHighSurrogate(value.charAt(endIndex - 1))) {
            endIndex--;
        }
        return value.substring(0, endIndex);
    }
}
