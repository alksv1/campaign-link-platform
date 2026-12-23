package com.alksv1.campaignlink.trackinglink.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.net.MalformedURLException;
import java.net.URI;

@Schema(description = "创建渠道短链请求")
public record TrackingLinkCreateRequest(
        @Schema(description = "投放渠道标识（最长 64 字符）", example = "wechat")
        @NotBlank @Size(max = 64) String channel,
        @Schema(description = "目标落地页 URL（仅支持 http 或 https，最长 2048 字符）", example = "https://example.com/landing?utm_source=wechat")
        @NotBlank @Size(max = 2048) String targetUrl,
        @Schema(
                description = "短链状态（可选，默认 DRAFT）",
                example = "DRAFT",
                defaultValue = "DRAFT",
                allowableValues = {"DRAFT", "ACTIVE", "PAUSED", "DISABLED"},
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Pattern(regexp = "DRAFT|ACTIVE|PAUSED|DISABLED") String status
) {
    @AssertTrue(message = "目标地址必须是合法的 http 或 https URL")
    public boolean isTargetUrlValid() {
        if (targetUrl == null || targetUrl.isBlank()) {
            return true;
        }
        try {
            URI uri = URI.create(targetUrl);
            String scheme = uri.getScheme();
            boolean validScheme = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
            boolean validHost = uri.getHost() != null && !uri.getHost().isBlank();
            int port = uri.getPort();
            boolean validPort = port == -1 || (port >= 1 && port <= 65535);
            if (!validScheme || !validHost || !validPort) {
                return false;
            }
            uri.toURL();
            return true;
        } catch (IllegalArgumentException | MalformedURLException exception) {
            return false;
        }
    }
}
