package com.alksv1.campaignlink.shortlink.mapper;

import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ShortLinkMapper {

    int insert(ShortLink shortLink);

    ShortLink findById(@Param("id") long id);

    ShortLink findByRequestId(@Param("requestId") String requestId);

    ShortLink findByShortCode(@Param("shortCode") String shortCode);

    int updateTargetUrlByShortCode(
            @Param("shortCode") String shortCode,
            @Param("targetUrl") String targetUrl
    );

    int updateStatusByShortCode(
            @Param("shortCode") String shortCode,
            @Param("status") String status
    );

    List<String> findShortCodesForPolicySync(
            @Param("appId") String appId,
            @Param("bizType") String bizType,
            @Param("bizId") String bizId,
            @Param("syncVersion") long syncVersion
    );

    int batchSyncPolicy(
            @Param("appId") String appId,
            @Param("bizType") String bizType,
            @Param("bizId") String bizId,
            @Param("syncVersion") long syncVersion,
            @Param("policyStatus") String policyStatus,
            @Param("validFrom") LocalDateTime validFrom,
            @Param("validUntil") LocalDateTime validUntil,
            @Param("updateWindow") boolean updateWindow
    );

    List<ShortLink> selectShortCodePageAfterId(
            @Param("afterId") long afterId,
            @Param("limit") int limit
    );
}
