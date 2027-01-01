package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;

import java.time.LocalDateTime;

public record RouteSnapshot(
        String shortCode,
        String targetUrl,
        ShortLinkStatus status,
        String statusReason,
        LocalDateTime validFrom,
        LocalDateTime validUntil,
        String bizType,
        String bizId
) {

    public static RouteSnapshot from(ShortLink shortLink) {
        return new RouteSnapshot(
                shortLink.getShortCode(),
                shortLink.getTargetUrl(),
                shortLink.getStatus(),
                shortLink.getStatusReason(),
                shortLink.getValidFrom(),
                shortLink.getValidUntil(),
                shortLink.getBizType(),
                shortLink.getBizId()
        );
    }

    public RedirectTarget toRedirectTarget() {
        return new RedirectTarget(
                shortCode,
                targetUrl,
                bizType,
                bizId
        );
    }
}
