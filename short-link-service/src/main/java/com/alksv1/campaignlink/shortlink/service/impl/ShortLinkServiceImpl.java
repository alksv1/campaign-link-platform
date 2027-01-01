package com.alksv1.campaignlink.shortlink.service.impl;

import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyResponse;
import com.alksv1.campaignlink.common.contract.shortlink.CreateShortLinkRequest;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkResponse;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.common.util.ShortCodeValidator;
import com.alksv1.campaignlink.common.util.TargetUrlValidator;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.event.RouteCacheInvalidationEvent;
import com.alksv1.campaignlink.shortlink.event.ShortLinkCreatedEvent;
import com.alksv1.campaignlink.shortlink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.service.ShortCodeGenerator;
import com.alksv1.campaignlink.shortlink.service.ShortLinkService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

@Service
public class ShortLinkServiceImpl implements ShortLinkService {

    public static final int MAX_SHORT_CODE_ATTEMPTS = 5;

    private final ShortLinkMapper shortLinkMapper;
    private final ShortCodeGenerator shortCodeGenerator;
    private final TransactionTemplate attemptTransactionTemplate;
    private final ApplicationEventPublisher eventPublisher;

    public ShortLinkServiceImpl(
            ShortLinkMapper shortLinkMapper,
            ShortCodeGenerator shortCodeGenerator,
            PlatformTransactionManager transactionManager,
            ApplicationEventPublisher eventPublisher
    ) {
        this.shortLinkMapper = Objects.requireNonNull(shortLinkMapper, "shortLinkMapper must not be null");
        this.shortCodeGenerator = Objects.requireNonNull(shortCodeGenerator, "shortCodeGenerator must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.attemptTransactionTemplate = template;
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
    }

    @Override
    public ShortLinkResponse create(CreateShortLinkRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Create short link request must not be null");
        }
        String requestId = requireNonBlankTrimmed(request.requestId(), "requestId", 64);
        String appId = request.resolvedAppId();
        String bizType = requireNonBlankTrimmed(request.bizType(), "bizType", 64);
        String bizId = requireNonBlankTrimmed(request.bizId(), "bizId", 128);
        String normalizedTargetUrl = TargetUrlValidator.normalize(request.targetUrl());
        validateWindow(request.validFrom(), request.validUntil());

        ShortLink existing = shortLinkMapper.findByRequestId(requestId);
        if (existing != null) {
            return existing.toResponse();
        }

        ShortLinkStatus initialStatus = request.resolvedStatus();
        String seed = appId + ":" + bizType + ":" + bizId;

        DuplicateKeyException lastCollision = null;
        for (int attempt = 1; attempt <= MAX_SHORT_CODE_ATTEMPTS; attempt++) {
            String shortCode = shortCodeGenerator.generate(seed, normalizedTargetUrl);
            ShortLink shortLink = new ShortLink();
            shortLink.setRequestId(requestId);
            shortLink.setShortCode(shortCode);
            shortLink.setTargetUrl(normalizedTargetUrl);
            shortLink.setStatus(initialStatus.name());
            shortLink.setPolicyStatus(ShortLinkPolicyStatus.NORMAL.name());
            shortLink.setValidFrom(request.validFrom());
            shortLink.setValidUntil(request.validUntil());
            shortLink.setAppId(appId);
            shortLink.setBizType(bizType);
            shortLink.setBizId(bizId);
            shortLink.setSyncVersion(0L);

            try {
                ShortLink saved = attemptTransactionTemplate.execute(status -> {
                    shortLinkMapper.insert(shortLink);
                    return shortLinkMapper.findById(shortLink.getId());
                });
                ShortLinkResponse response = saved.toResponse();
                eventPublisher.publishEvent(new ShortLinkCreatedEvent(response.id(), response.shortCode()));
                return response;
            } catch (DuplicateKeyException exception) {
                ShortLink concurrentExisting = shortLinkMapper.findByRequestId(requestId);
                if (concurrentExisting != null) {
                    return concurrentExisting.toResponse();
                }
                lastCollision = exception;
            }
        }
        throw new ShortCodeGenerationException(MAX_SHORT_CODE_ATTEMPTS, lastCollision);
    }

    @Override
    @Transactional(readOnly = true)
    public ShortLinkResponse getByShortCode(String shortCode) {
        if (!ShortCodeValidator.isValid(shortCode)) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        ShortLink link = shortLinkMapper.findByShortCode(shortCode);
        if (link == null || !Objects.equals(shortCode, link.getShortCode())) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        return link.toResponse();
    }

    @Override
    @Transactional
    public ShortLinkResponse updateTargetUrl(String shortCode, String targetUrl) {
        String normalizedTargetUrl = TargetUrlValidator.normalize(targetUrl);
        if (!ShortCodeValidator.isValid(shortCode)) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        int updated = shortLinkMapper.updateTargetUrlByShortCode(shortCode, normalizedTargetUrl);
        if (updated == 0) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        ShortLink reloaded = shortLinkMapper.findByShortCode(shortCode);
        if (reloaded == null || !Objects.equals(shortCode, reloaded.getShortCode())) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        eventPublisher.publishEvent(RouteCacheInvalidationEvent.single(shortCode, "target_url_updated"));
        return reloaded.toResponse();
    }

    @Override
    @Transactional
    public ShortLinkResponse updateStatus(String shortCode, ShortLinkStatus status) {
        if (status == null) {
            throw new IllegalArgumentException("status must not be null");
        }
        if (!ShortCodeValidator.isValid(shortCode)) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        int updated = shortLinkMapper.updateStatusByShortCode(shortCode, status.name());
        if (updated == 0) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        ShortLink reloaded = shortLinkMapper.findByShortCode(shortCode);
        if (reloaded == null || !Objects.equals(shortCode, reloaded.getShortCode())) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        eventPublisher.publishEvent(RouteCacheInvalidationEvent.single(shortCode, "status_updated"));
        return reloaded.toResponse();
    }

    @Override
    @Transactional
    public BatchSyncPolicyResponse batchSyncPolicy(BatchSyncPolicyRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Batch sync policy request must not be null");
        }
        String appId = request.resolvedAppId();
        String bizType = requireNonBlankTrimmed(request.bizType(), "bizType", 64);
        String bizId = requireNonBlankTrimmed(request.bizId(), "bizId", 128);
        if (request.syncVersion() == null || request.syncVersion() <= 0) {
            throw new IllegalArgumentException("syncVersion must be positive");
        }
        if (request.policyStatus() == null) {
            throw new IllegalArgumentException("policyStatus must not be null");
        }
        if (request.updateWindow()) {
            validateWindow(request.validFrom(), request.validUntil());
        }

        // Pre-fetch affected short codes inside the transaction before updating so AFTER_COMMIT
        // cache invalidation never acquires a second HikariCP connection.
        List<String> affectedShortCodes = shortLinkMapper.findShortCodesForPolicySync(
                appId, bizType, bizId, request.syncVersion()
        );
        if (affectedShortCodes == null || affectedShortCodes.isEmpty()) {
            return new BatchSyncPolicyResponse(0, false);
        }

        int affectedCount = shortLinkMapper.batchSyncPolicy(
                appId,
                bizType,
                bizId,
                request.syncVersion(),
                request.policyStatus().name(),
                request.validFrom(),
                request.validUntil(),
                request.updateWindow()
        );
        if (affectedCount <= 0) {
            return new BatchSyncPolicyResponse(0, false);
        }

        eventPublisher.publishEvent(RouteCacheInvalidationEvent.batch(
                affectedShortCodes,
                "policy_sync:" + request.policyStatus().name()
        ));
        return new BatchSyncPolicyResponse(affectedCount, true);
    }

    private static void validateWindow(LocalDateTime validFrom, LocalDateTime validUntil) {
        if (validFrom != null && validUntil != null && validUntil.isBefore(validFrom)) {
            throw new IllegalArgumentException("validUntil must not be before validFrom");
        }
    }

    private static String requireNonBlankTrimmed(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(fieldName + " length must not exceed " + maxLength);
        }
        return trimmed;
    }
}
