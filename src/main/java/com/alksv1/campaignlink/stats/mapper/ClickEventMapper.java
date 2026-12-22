package com.alksv1.campaignlink.stats.mapper;

import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.entity.ClickEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface ClickEventMapper {

    int insert(ClickEvent clickEvent);

    ClickEvent selectById(@Param("id") long id);

    long countByCampaignId(@Param("campaignId") long campaignId);

    List<ChannelClickStats> countGroupByChannel(@Param("campaignId") long campaignId);
}
