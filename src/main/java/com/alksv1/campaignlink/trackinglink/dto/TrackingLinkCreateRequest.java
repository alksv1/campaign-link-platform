package com.alksv1.campaignlink.trackinglink.dto;

import com.alksv1.campaignlink.trackinglink.validation.TargetUrlNormalizer;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "创建渠道短链请求")
public record TrackingLinkCreateRequest(
        @Schema(description = "投放渠道标识（最长 64 字符）", example = "wechat")
        @NotBlank @Size(max = 64) String channel,
        @Schema(description = "目标落地页 URL（仅支持 http 或 https，ASCII 编码后最长 2048 字符）", example = "https://example.com/landing?utm_source=wechat")
        @NotBlank @Size(max = TargetUrlNormalizer.MAX_LENGTH) String targetUrl,
        @Schema(
                description = "短链状态（可选，默认 DRAFT）",
                example = "DRAFT",
                defaultValue = "DRAFT",
                allowableValues = {"DRAFT", "ACTIVE", "PAUSED", "DISABLED"},
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Pattern(regexp = "DRAFT|ACTIVE|PAUSED|DISABLED") String status
) {
    @AssertTrue(message = "目标地址必须是合法的 http 或 https URL，且编码后长度不超过 2048 个字符")
    public boolean isTargetUrlValid() {
        if (targetUrl == null || targetUrl.isBlank()) {
            return true;
        }
        return TargetUrlNormalizer.isValid(targetUrl);
    }
}
