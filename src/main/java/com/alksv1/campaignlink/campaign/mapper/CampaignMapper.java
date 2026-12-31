package com.alksv1.campaignlink.campaign.mapper;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface CampaignMapper {

    Campaign selectById(@Param("id") long id);

    List<Campaign> selectPage(@Param("status") String status,
                              @Param("limit") int limit,
                              @Param("offset") int offset);

    long countByStatus(@Param("status") String status);

    int insert(Campaign campaign);

    int updateById(Campaign campaign);

    int blockById(@Param("id") long id,
                  @Param("reason") String reason,
                  @Param("blockedAt") LocalDateTime blockedAt);

    int unblockById(@Param("id") long id,
                    @Param("targetStatus") String targetStatus,
                    @Param("updatedAt") LocalDateTime updatedAt);

    List<Campaign> findBlockedCampaigns();
}
