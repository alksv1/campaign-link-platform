package com.alksv1.campaignlink.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.tags.Tag;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI campaignLinkOpenAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("CampaignLink Platform API")
                        .description("面向营销活动投放场景的渠道短链与点击归因平台 API。支持营销活动管理、多渠道投放短链生成与状态控制、HTTP 302 短链跳转及活动与渠道维度点击统计。")
                        .version("v0.4.0"))
                .tags(List.of(
                        new Tag().name("Campaigns").description("营销活动管理：创建、查询与更新活动及其状态与有效时间窗口"),
                        new Tag().name("Tracking Links").description("渠道短链管理：为活动生成 8 位区分大小写短码、查询短链及切换短链状态"),
                        new Tag().name("Redirect").description("短链 302 跳转：校验短链与活动状态及时间窗口，返回 302 Found 并记录点击事件"),
                        new Tag().name("Campaign Stats").description("点击统计：按活动查询总点击数及各渠道点击分布"),
                        new Tag().name("Hotkeys").description("实时热点观测：查询 HeavyKeeper Top-K 热点短码、估算访问频次与 L1 自动晋升滞回状态")
                ));
    }
}
