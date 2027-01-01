package com.alksv1.campaignlink.campaign.link;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkResponse;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface LinkMapper {
    @Select("SELECT * FROM campaign_link WHERE request_id = #{requestId}")
    CampaignLink byRequest(String requestId);

    @Select("SELECT * FROM campaign_link WHERE short_code = #{shortCode}")
    CampaignLink byCode(String shortCode);

    @Select("SELECT * FROM campaign_link WHERE campaign_id = #{campaignId} ORDER BY id")
    List<CampaignLink> list(long campaignId);

    @Insert("""
            INSERT INTO campaign_link(request_id, campaign_id, channel, short_code, target_url,
                                      status, valid_from, valid_until)
            VALUES (#{link.requestId}, #{campaignId}, #{channel}, #{link.shortCode}, #{link.targetUrl},
                    #{link.status}, #{link.validFrom}, #{link.validUntil})
            """)
    void insert(long campaignId, String channel, ShortLinkResponse link);

    @Update("UPDATE campaign_link SET target_url = #{url} WHERE short_code = #{code}")
    void target(String code, String url);

    @Update("UPDATE campaign_link SET status = #{status} WHERE short_code = #{code}")
    void status(String code, ShortLinkStatus status);
}
