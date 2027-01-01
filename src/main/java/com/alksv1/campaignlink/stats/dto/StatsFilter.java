package com.alksv1.campaignlink.stats.dto;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

public record StatsFilter(long campaignId, LocalDateTime from, LocalDateTime to, String channel, Long trackingLinkId) {

    public StatsFilter bounded(Clock clock, int defaultDays, int maxDays) {
        LocalDateTime end = to == null ? LocalDateTime.now(clock).truncatedTo(ChronoUnit.MILLIS) : to;
        if (end.getYear() < 1000 || end.getYear() > 9999) {
            throw new IllegalArgumentException("to 超出数据库日期范围");
        }
        LocalDateTime start = from == null ? end.minusDays(defaultDays) : from;
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("from 不能晚于 to");
        }
        if (start.getYear() < 1000 || Duration.between(start, end).compareTo(Duration.ofDays(maxDays)) > 0) {
            throw new IllegalArgumentException("from 超出查询范围，最多可查询 " + maxDays + " 天");
        }
        String normalizedChannel = channel == null || channel.isBlank() ? null : channel.trim().toLowerCase(Locale.ROOT);
        return new StatsFilter(campaignId, start, end, normalizedChannel, trackingLinkId);
    }
}
