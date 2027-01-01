package com.alksv1.campaignlink.trackinglink.service.impl;

import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.common.dto.PageResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkStatusUpdateRequest;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkCreatedEvent;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkStatusUpdatedEvent;
import com.alksv1.campaignlink.trackinglink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.service.ShortCodeGenerator;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import com.alksv1.campaignlink.trackinglink.validation.TargetUrlNormalizer;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;

@Service
public class TrackingLinkServiceImpl implements TrackingLinkService {

    public static final int MAX_SHORT_CODE_ATTEMPTS = 5;
    public static final int MAX_PAGE_SIZE = 100;

    private final TrackingLinkMapper trackingLinkMapper;
    private final CampaignService campaignService;
    private final ShortCodeGenerator shortCodeGenerator;
    private final TransactionTemplate attemptTransactionTemplate;
    private final ApplicationEventPublisher eventPublisher;

    public TrackingLinkServiceImpl(
            TrackingLinkMapper trackingLinkMapper,
            CampaignService campaignService,
            ShortCodeGenerator shortCodeGenerator,
            PlatformTransactionManager transactionManager,
            ApplicationEventPublisher eventPublisher
    ) {
        this.trackingLinkMapper = trackingLinkMapper;
        this.campaignService = campaignService;
        this.shortCodeGenerator = shortCodeGenerator;
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.attemptTransactionTemplate = template;
        this.eventPublisher = eventPublisher;
    }

    @Override
    public TrackingLinkResponse create(long campaignId, TrackingLinkCreateRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("创建短链请求不能为空");
        }
        String normalizedTargetUrl = TargetUrlNormalizer.normalize(request.targetUrl());
        campaignService.getById(campaignId);

        DuplicateKeyException lastCollision = null;
        for (int attempt = 1; attempt <= MAX_SHORT_CODE_ATTEMPTS; attempt++) {
            String shortCode = shortCodeGenerator.generate(campaignId, normalizedTargetUrl);
            TrackingLink trackingLink = new TrackingLink();
            trackingLink.setCampaignId(campaignId);
            trackingLink.setChannel(request.channel());
            trackingLink.setShortCode(shortCode);
            trackingLink.setTargetUrl(normalizedTargetUrl);
            trackingLink.setStatus(request.status());
            try {
                TrackingLink saved = attemptTransactionTemplate.execute(status -> {
                    trackingLinkMapper.insert(trackingLink);
                    return trackingLinkMapper.selectById(trackingLink.getId());
                });
                TrackingLinkResponse response = TrackingLinkResponse.from(saved);
                // 短链持久化成功后同步发布创建事件，由布隆过滤器监听器在 HTTP 201 返回前写入位图
                eventPublisher.publishEvent(new TrackingLinkCreatedEvent(response.id(), response.shortCode()));
                return response;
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
        if (trackingLink == null || !Objects.equals(shortCode, trackingLink.getShortCode())) {
            throw new TrackingLinkNotFoundException(shortCode);
        }
        return TrackingLinkResponse.from(trackingLink);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<TrackingLinkResponse> listByCampaignId(long campaignId, int page, int size) {
        if (page < 1) {
            throw new IllegalArgumentException("page must be >= 1");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        campaignService.getById(campaignId);
        long total = trackingLinkMapper.countByCampaignId(campaignId);
        long offset = (long) (page - 1) * size;
        if (total == 0 || offset >= total) {
            return PageResponse.of(List.of(), page, size, total);
        }
        List<TrackingLinkResponse> items = trackingLinkMapper.selectPageByCampaignId(campaignId, size, Math.toIntExact(offset)).stream()
                .map(TrackingLinkResponse::from)
                .toList();
        return PageResponse.of(items, page, size, total);
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED, readOnly = true)
    public List<String> listShortCodesByCampaignId(long campaignId) {
        return trackingLinkMapper.selectShortCodesByCampaignId(campaignId);
    }

    @Override
    @Transactional
    public TrackingLinkResponse updateStatus(long id, TrackingLinkStatusUpdateRequest request) {
        trackingLinkMapper.updateStatusById(id, request.status());
        TrackingLinkResponse updated = getById(id);
        // 仅在数据库更新成功且确认记录存在后发布事件；缓存删除由监听器在 AFTER_COMMIT 阶段执行，
        // 避免事务未提交前删缓存被并发读请求用旧库数据重新回填。
        eventPublisher.publishEvent(new TrackingLinkStatusUpdatedEvent(updated.id(), updated.shortCode()));
        return updated;
    }
}
