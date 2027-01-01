package com.alksv1.campaignlink.stats.mapper;

import com.alksv1.campaignlink.stats.dto.CampaignLinksResponse.LinkClickStats;
import com.alksv1.campaignlink.stats.dto.CampaignTrendResponse.TrendPoint;
import com.alksv1.campaignlink.stats.dto.StatsFilter;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultType;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.session.ResultHandler;

import java.util.List;

@Mapper
public interface CampaignStatsReadMapper {

    String FILTERS = """
            <if test="filter.channel != null">AND LOWER(channel) = #{filter.channel}</if>
            <if test="filter.trackingLinkId != null">AND tracking_link_id = #{filter.trackingLinkId}</if>
            """;

    String EVENT_RANGE = """
            FROM click_event
            WHERE campaign_id = #{filter.campaignId}
              AND clicked_at >= #{filter.from} AND clicked_at &lt; #{filter.to}
            """ + FILTERS;

    String MINUTE_RANGE = """
            FROM click_stats_minute
            WHERE campaign_id = #{filter.campaignId}
              AND stat_minute >= #{filter.from} AND stat_minute &lt; #{filter.to}
            """ + FILTERS;

    @Select("""
            <script>
            SELECT TIMESTAMPADD(MINUTE, HOUR(clicked_at) * 60
                       <if test="!hourly">+ MINUTE(clicked_at)</if>, CAST(clicked_at AS DATE)) AS bucket_start,
                   COUNT(*) AS clicks
            """ + EVENT_RANGE + """
            GROUP BY bucket_start
            </script>
            """)
    List<TrendPoint> countEventBuckets(@Param("filter") StatsFilter filter, @Param("hourly") boolean hourly);

    @Select("""
            <script>
            SELECT <choose>
                       <when test="hourly">TIMESTAMPADD(HOUR, HOUR(stat_minute), CAST(stat_minute AS DATE))</when>
                       <otherwise>stat_minute</otherwise>
                   </choose> AS bucket_start,
                   SUM(click_count) AS clicks
            """ + MINUTE_RANGE + """
            GROUP BY bucket_start
            </script>
            """)
    List<TrendPoint> sumMinuteBuckets(@Param("filter") StatsFilter filter, @Param("hourly") boolean hourly);

    @Select("""
            SELECT l.id AS tracking_link_id, l.short_code, l.channel, l.target_url, l.status,
                   COALESCE(e.event_clicks, 0) + COALESCE(m.minute_clicks, 0) AS clicks
            FROM tracking_link l
            LEFT JOIN (
                SELECT tracking_link_id, COUNT(*) AS event_clicks
                FROM click_event
                WHERE campaign_id = #{campaignId}
                GROUP BY tracking_link_id
            ) e ON e.tracking_link_id = l.id
            LEFT JOIN (
                SELECT tracking_link_id, SUM(click_count) AS minute_clicks
                FROM click_stats_minute
                WHERE campaign_id = #{campaignId}
                GROUP BY tracking_link_id
            ) m ON m.tracking_link_id = l.id
            WHERE l.campaign_id = #{campaignId}
            ORDER BY clicks DESC, l.id ASC
            """)
    List<LinkClickStats> selectLinkStats(@Param("campaignId") long campaignId);

    // V3 只存储原始 User-Agent，按 UA 计数后逐组交给和异步写入相同的解析器。
    @Select("""
            <script>
            SELECT user_agent, COUNT(*) AS clicks
            """ + EVENT_RANGE + """
            GROUP BY user_agent
            </script>
            """)
    @ResultType(UserAgentCount.class)
    void countByUserAgent(@Param("filter") StatsFilter filter, ResultHandler<UserAgentCount> handler);

    @Select("""
            <script>
            SELECT device_type, browser_type, SUM(click_count) AS clicks
            """ + MINUTE_RANGE + """
            GROUP BY device_type, browser_type
            </script>
            """)
    List<DimensionCount> sumByDimensions(@Param("filter") StatsFilter filter);

    record UserAgentCount(String userAgent, long clicks) {
    }

    record DimensionCount(String deviceType, String browserType, long clicks) {
    }
}
