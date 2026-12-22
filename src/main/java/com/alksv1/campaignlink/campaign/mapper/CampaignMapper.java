package com.alksv1.campaignlink.campaign.mapper;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface CampaignMapper {

    Campaign selectById(@Param("id") long id);

    List<Campaign> selectAll();

    int insert(Campaign campaign);

    int updateById(Campaign campaign);
}
