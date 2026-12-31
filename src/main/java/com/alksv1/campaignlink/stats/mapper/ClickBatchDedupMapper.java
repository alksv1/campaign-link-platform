package com.alksv1.campaignlink.stats.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ClickBatchDedupMapper {

    int insertIgnore(
            @Param("batchId") String batchId,
            @Param("itemCount") int itemCount,
            @Param("totalClicks") long totalClicks
    );
}
