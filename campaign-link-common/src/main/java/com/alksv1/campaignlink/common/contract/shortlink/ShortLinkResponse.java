package com.alksv1.campaignlink.common.contract.shortlink;

import java.time.LocalDateTime;

public record ShortLinkResponse(
        Long id,
        String requestId,
        String shortCode,
        String targetUrl,
        ShortLinkStatus status,
        ShortLinkPolicyStatus policyStatus,
        LocalDateTime validFrom,
        LocalDateTime validUntil,
        LocalDateTime policyValidFrom,
        LocalDateTime policyValidUntil,
        String appId,
        String bizType,
        String bizId,
        long syncVersion,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
