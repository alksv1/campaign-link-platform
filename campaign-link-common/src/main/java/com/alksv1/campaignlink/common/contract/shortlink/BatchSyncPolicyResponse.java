package com.alksv1.campaignlink.common.contract.shortlink;

public record BatchSyncPolicyResponse(
        int affectedCount,
        boolean applied
) {
}
