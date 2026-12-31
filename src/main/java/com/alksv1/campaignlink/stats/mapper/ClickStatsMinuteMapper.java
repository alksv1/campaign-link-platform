package com.alksv1.campaignlink.stats.mapper;

import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface ClickStatsMinuteMapper {

    int batchUpsert(@Param("buckets") List<ClickStatsBucket> buckets);

    long sumTotalClicksByCampaignId(@Param("campaignId") long campaignId);

    List<ChannelClickStats> sumChannelClicksByCampaignId(@Param("campaignId") long campaignId);
}
