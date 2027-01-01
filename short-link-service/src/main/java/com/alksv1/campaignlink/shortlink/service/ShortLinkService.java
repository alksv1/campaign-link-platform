package com.alksv1.campaignlink.shortlink.service;

import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyResponse;
import com.alksv1.campaignlink.common.contract.shortlink.CreateShortLinkRequest;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkResponse;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;

public interface ShortLinkService {

    ShortLinkResponse create(CreateShortLinkRequest request);

    ShortLinkResponse getByShortCode(String shortCode);

    ShortLinkResponse updateTargetUrl(String shortCode, String targetUrl);

    ShortLinkResponse updateStatus(String shortCode, ShortLinkStatus status);

    BatchSyncPolicyResponse batchSyncPolicy(BatchSyncPolicyRequest request);
}
