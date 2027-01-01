package com.alksv1.campaignlink.campaign.stats;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ClickStatsMapper {
    record Bucket(long campaignId, String shortCode, String channel, LocalDateTime minute,
                  String device, String browser) {}
    record Count(Bucket key, long clicks) {}

    @Insert("INSERT IGNORE INTO click_batch_dedup(batch_id) VALUES (#{batchId})")
    int claim(String batchId);

    @Insert("""
            <script>
            INSERT INTO click_stats_minute(campaign_id, short_code, channel, stat_minute,
                                           device_type, browser_type, click_count)
            VALUES
            <foreach collection="counts" item="row" separator=",">
                (#{row.key.campaignId}, #{row.key.shortCode}, #{row.key.channel}, #{row.key.minute},
                 #{row.key.device}, #{row.key.browser}, #{row.clicks})
            </foreach>
            ON DUPLICATE KEY UPDATE click_count = click_count + VALUES(click_count)
            </script>
            """)
    void upsert(@Param("counts") List<Count> counts);
}
