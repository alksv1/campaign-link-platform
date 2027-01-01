package com.alksv1.campaignlink.campaign.management;

import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface CampaignMapper {
    class NewCampaign {
        public Long id;
        public final Campaign.Input input;

        public NewCampaign(Campaign.Input input) {
            this.input = input;
        }
    }

    @Insert("""
            INSERT INTO campaign(name, description, status, start_time, end_time)
            VALUES (#{input.name}, #{input.description}, COALESCE(#{input.status}, 'DRAFT'),
                    #{input.startTime}, #{input.endTime})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id")
    void insert(NewCampaign row);

    @Select("SELECT * FROM campaign WHERE id = #{id}")
    Campaign find(long id);

    @Select("SELECT * FROM campaign WHERE id = #{id} FOR UPDATE")
    Campaign lock(long id);

    @Select("SELECT * FROM campaign ORDER BY id DESC")
    List<Campaign> list();

    @Update("""
            UPDATE campaign SET name = #{input.name}, description = #{input.description},
                status = COALESCE(#{input.status}, status), start_time = #{input.startTime}, end_time = #{input.endTime}
            WHERE id = #{id}
            """)
    void update(long id, Campaign.Input input);

    @Update("UPDATE campaign SET status = #{status} WHERE id = #{id}")
    void status(long id, Campaign.Status status);

    @Update("UPDATE campaign SET sync_version = sync_version + 1 WHERE id = #{id}")
    void incrementVersion(long id);
}
