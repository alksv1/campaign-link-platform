package com.alksv1.campaignlink.common.contract.shortlink;

import jakarta.validation.constraints.NotNull;

public record UpdateShortLinkStatusRequest(
        @NotNull ShortLinkStatus status
) {
}
