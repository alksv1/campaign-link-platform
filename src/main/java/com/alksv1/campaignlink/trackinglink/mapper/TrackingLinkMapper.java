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

    List<TrackingLink> selectPageByCampaignId(@Param("campaignId") Long campaignId,
                                              @Param("limit") int limit,
                                              @Param("offset") int offset);

    long countByCampaignId(@Param("campaignId") Long campaignId);

    List<String> selectShortCodesByCampaignId(@Param("campaignId") Long campaignId);

    List<TrackingLink> selectNonActiveShortCodeStatusesByCampaignId(@Param("campaignId") Long campaignId);

    List<TrackingLink> selectShortCodePageAfterId(@Param("afterId") long afterId, @Param("limit") int limit);

    int updateStatusById(@Param("id") long id, @Param("status") String status);
}
