package com.alksv1.campaignlink.redirect.mapper;

import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface RouteSnapshotMapper {

    /**
     * 通过单条 {@code tracking_link INNER JOIN campaign} 原子查询加载路由快照，
     * 避免分两次查表在并发写期间读出跨表撕裂快照并减少一次冷回源数据库往返。
     */
    RouteSnapshot selectByShortCode(@Param("shortCode") String shortCode);
}
