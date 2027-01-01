package com.alksv1.campaignlink.shortlink.service;

import com.alksv1.campaignlink.shortlink.dto.BatchSyncShortLinkCommand;
import com.alksv1.campaignlink.shortlink.dto.CreateShortLinkCommand;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;

import java.util.List;
import java.util.Optional;

public interface ShortLinkCoreService {

    ShortLink createShortLink(CreateShortLinkCommand command);

    ShortLink updateStatus(String shortCode, ShortLinkStatus status);

    ShortLink updateStatus(String shortCode, ShortLinkStatus status, String statusReason);

    List<String> batchSyncByBiz(String bizType, String bizId, BatchSyncShortLinkCommand command);

    Optional<ShortLink> findByShortCode(String shortCode);

    List<ShortLink> findShortCodePageAfterId(long afterId, int limit);
}
