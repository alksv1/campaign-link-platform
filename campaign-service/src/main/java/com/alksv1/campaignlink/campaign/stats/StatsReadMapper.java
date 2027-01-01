package com.alksv1.campaignlink.campaign.stats;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface StatsReadMapper {
    record Channel(String channel, long clicks) {}
    record Point(LocalDateTime bucketStart, long clicks) {}
    record Link(long id, String shortCode, String channel, String targetUrl, String status, long clicks) {}
    record Device(String deviceType, long clicks) {}
    record Browser(String browserType, long clicks) {}
    record Range(long campaignId, LocalDateTime from, LocalDateTime to, String channel, String shortCode) {}

    String RANGE = """
            FROM click_stats_minute
            WHERE campaign_id = #{range.campaignId}
              AND stat_minute >= #{range.from} AND stat_minute &lt; #{range.to}
            <if test="range.channel != null">AND LOWER(channel) = LOWER(#{range.channel})</if>
            <if test="range.shortCode != null">AND short_code = #{range.shortCode}</if>
            """;

    @Select("""
            SELECT MIN(channel) AS channel, SUM(click_count) AS clicks
            FROM click_stats_minute WHERE campaign_id = #{campaignId}
            GROUP BY LOWER(channel) ORDER BY clicks DESC, channel ASC
            """)
    List<Channel> channels(long campaignId);

    @Select("""
            <script>
            SELECT <choose>
                <when test="hourly">TIMESTAMPADD(HOUR, HOUR(stat_minute), CAST(stat_minute AS DATE))</when>
                <otherwise>stat_minute</otherwise>
            </choose> AS bucket_start, SUM(click_count) AS clicks
            """ + RANGE + """
            GROUP BY bucket_start ORDER BY bucket_start
            </script>
            """)
    List<Point> trend(@Param("range") Range range, @Param("hourly") boolean hourly);

    @Select("""
            SELECT l.id, l.short_code, l.channel, l.target_url, l.status, COALESCE(s.clicks, 0) AS clicks
            FROM campaign_link l LEFT JOIN (
                SELECT short_code, SUM(click_count) AS clicks FROM click_stats_minute
                WHERE campaign_id = #{campaignId} GROUP BY short_code
            ) s ON s.short_code = l.short_code
            WHERE l.campaign_id = #{campaignId} ORDER BY clicks DESC, l.id ASC
            """)
    List<Link> links(long campaignId);

    @Select("""
            <script>
            SELECT device_type, SUM(click_count) AS clicks
            """ + RANGE + """
            GROUP BY device_type ORDER BY clicks DESC, device_type ASC
            </script>
            """)
    List<Device> devices(@Param("range") Range range);

    @Select("""
            <script>
            SELECT browser_type, SUM(click_count) AS clicks
            """ + RANGE + """
            GROUP BY browser_type ORDER BY clicks DESC, browser_type ASC
            </script>
            """)
    List<Browser> browsers(@Param("range") Range range);
}
