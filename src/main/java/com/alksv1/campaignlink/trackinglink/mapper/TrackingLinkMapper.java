package com.alksv1.campaignlink.trackinglink.mapper;

import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface TrackingLinkMapper {

    int insert(TrackingLink trackingLink);

    TrackingLink selectById(@Param("id") long id);

    TrackingLink selectByShortCode(@Param("shortCode") String shortCode);

    List<TrackingLink> selectByCampaignId(@Param("campaignId") long campaignId);

    int updateStatusById(@Param("id") long id, @Param("status") String status);
}
