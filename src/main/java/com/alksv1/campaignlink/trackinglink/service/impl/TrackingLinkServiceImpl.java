package com.alksv1.campaignlink.trackinglink.service.impl;

import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkStatusUpdateRequest;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.service.ShortCodeGenerator;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Service
public class TrackingLinkServiceImpl implements TrackingLinkService {

    public static final int MAX_SHORT_CODE_ATTEMPTS = 5;

    private final TrackingLinkMapper trackingLinkMapper;
    private final CampaignService campaignService;
    private final ShortCodeGenerator shortCodeGenerator;
    private final TransactionTemplate attemptTransactionTemplate;

    public TrackingLinkServiceImpl(
            TrackingLinkMapper trackingLinkMapper,
            CampaignService campaignService,
            ShortCodeGenerator shortCodeGenerator,
            PlatformTransactionManager transactionManager
    ) {
        this.trackingLinkMapper = trackingLinkMapper;
        this.campaignService = campaignService;
        this.shortCodeGenerator = shortCodeGenerator;
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.attemptTransactionTemplate = template;
    }

    @Override
    public TrackingLinkResponse create(long campaignId, TrackingLinkCreateRequest request) {
        campaignService.getById(campaignId);

        DuplicateKeyException lastCollision = null;
        for (int attempt = 1; attempt <= MAX_SHORT_CODE_ATTEMPTS; attempt++) {
            String shortCode = shortCodeGenerator.generate(campaignId, request.targetUrl());
            TrackingLink trackingLink = new TrackingLink();
            trackingLink.setCampaignId(campaignId);
            trackingLink.setChannel(request.channel());
            trackingLink.setShortCode(shortCode);
            trackingLink.setTargetUrl(request.targetUrl());
            trackingLink.setStatus(request.status());
            try {
                TrackingLink saved = attemptTransactionTemplate.execute(status -> {
                    trackingLinkMapper.insert(trackingLink);
                    return trackingLinkMapper.selectById(trackingLink.getId());
                });
                return TrackingLinkResponse.from(saved);
            } catch (DuplicateKeyException exception) {
                lastCollision = exception;
            }
        }
        throw new ShortCodeGenerationException(MAX_SHORT_CODE_ATTEMPTS, lastCollision);
    }

    @Override
    public TrackingLinkResponse getById(long id) {
        TrackingLink trackingLink = trackingLinkMapper.selectById(id);
        if (trackingLink == null) {
            throw new TrackingLinkNotFoundException(id);
        }
        return TrackingLinkResponse.from(trackingLink);
    }

    @Override
    public TrackingLinkResponse getByShortCode(String shortCode) {
        TrackingLink trackingLink = trackingLinkMapper.selectByShortCode(shortCode);
        if (trackingLink == null) {
            throw new TrackingLinkNotFoundException(shortCode);
        }
        return TrackingLinkResponse.from(trackingLink);
    }

    @Override
    public List<TrackingLinkResponse> listByCampaignId(long campaignId) {
        campaignService.getById(campaignId);
        return trackingLinkMapper.selectByCampaignId(campaignId).stream()
                .map(TrackingLinkResponse::from)
                .toList();
    }

    @Override
    @Transactional
    public TrackingLinkResponse updateStatus(long id, TrackingLinkStatusUpdateRequest request) {
        trackingLinkMapper.updateStatusById(id, request.status());
        return getById(id);
    }
}
