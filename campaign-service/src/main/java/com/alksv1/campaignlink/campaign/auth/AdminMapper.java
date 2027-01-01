package com.alksv1.campaignlink.campaign.auth;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AdminMapper {
    record Admin(long id, String username, String passwordHash, String status) {}

    @Select("SELECT id, username, password_hash, status FROM admin_user WHERE username = #{username}")
    Admin find(String username);

    @Insert("INSERT INTO admin_user(username, password_hash) VALUES (#{username}, #{hash})")
    void insert(String username, String hash);
}
