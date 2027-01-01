package com.alksv1.campaignlink.shortlink.mapper;

import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ShortLinkMapper {

    int insert(ShortLink shortLink);

    ShortLink selectById(@Param("id") long id);

    ShortLink selectByShortCode(@Param("shortCode") String shortCode);

    List<ShortLink> selectShortCodePageAfterId(@Param("afterId") long afterId, @Param("limit") int limit);

    int updateStatusByShortCode(@Param("shortCode") String shortCode,
                                @Param("status") ShortLinkStatus status,
                                @Param("statusReason") String statusReason);

    List<String> selectShortCodesByBizAndMaxSyncVersion(@Param("bizType") String bizType,
                                                        @Param("bizId") String bizId,
                                                        @Param("syncVersion") long syncVersion);

    int batchSyncByBiz(@Param("bizType") String bizType,
                       @Param("bizId") String bizId,
                       @Param("status") ShortLinkStatus status,
                       @Param("statusReason") String statusReason,
                       @Param("updateValidityWindow") boolean updateValidityWindow,
                       @Param("validFrom") LocalDateTime validFrom,
                       @Param("validUntil") LocalDateTime validUntil,
                       @Param("syncVersion") long syncVersion);

    int batchUpdateStatusByBizAndShortCodes(@Param("bizType") String bizType,
                                            @Param("bizId") String bizId,
                                            @Param("syncVersion") long syncVersion,
                                            @Param("status") ShortLinkStatus status,
                                            @Param("statusReason") String statusReason,
                                            @Param("shortCodes") List<String> shortCodes);
}
