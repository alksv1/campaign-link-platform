package com.alksv1.campaignlink.shortlink.service.impl;

import com.alksv1.campaignlink.shortlink.dto.BatchSyncShortLinkCommand;
import com.alksv1.campaignlink.shortlink.dto.CreateShortLinkCommand;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.event.ShortLinkBatchSyncedEvent;
import com.alksv1.campaignlink.shortlink.event.ShortLinkCreatedEvent;
import com.alksv1.campaignlink.shortlink.event.ShortLinkStatusUpdatedEvent;
import com.alksv1.campaignlink.shortlink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.service.ShortCodeGenerator;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
import com.alksv1.campaignlink.shortlink.validation.TargetUrlNormalizer;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Service
public class ShortLinkCoreServiceImpl implements ShortLinkCoreService {

    public static final int MAX_SHORT_CODE_ATTEMPTS = 5;
    static final int OVERRIDE_BATCH_SIZE = 500;

    private final ShortLinkMapper shortLinkMapper;
    private final ShortCodeGenerator shortCodeGenerator;
    private final TransactionTemplate attemptTransactionTemplate;
    private final ApplicationEventPublisher eventPublisher;

    public ShortLinkCoreServiceImpl(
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
    public ShortLink createShortLink(CreateShortLinkCommand command) {
        if (command == null) {
            throw new IllegalArgumentException("创建短链核心命令不能为空");
        }
        String normalizedTargetUrl = TargetUrlNormalizer.normalize(command.targetUrl());
        String bizKey = command.bizType() + ":" + command.bizId();

        DuplicateKeyException lastCollision = null;
        for (int attempt = 1; attempt <= MAX_SHORT_CODE_ATTEMPTS; attempt++) {
            String shortCode = shortCodeGenerator.generate(bizKey, normalizedTargetUrl);
            ShortLink shortLink = new ShortLink();
            shortLink.setShortCode(shortCode);
            shortLink.setTargetUrl(normalizedTargetUrl);
            shortLink.setStatus(command.status());
            shortLink.setStatusReason(command.statusReason());
            shortLink.setValidFrom(command.validFrom());
            shortLink.setValidUntil(command.validUntil());
            shortLink.setAppId(command.appId());
            shortLink.setBizType(command.bizType());
            shortLink.setBizId(command.bizId());
            shortLink.setSyncVersion(command.syncVersion());
            try {
                return attemptTransactionTemplate.execute(status -> {
                    shortLinkMapper.insert(shortLink);
                    ShortLink saved = shortLinkMapper.selectById(shortLink.getId());
                    eventPublisher.publishEvent(new ShortLinkCreatedEvent(saved.getId(), saved.getShortCode()));
                    return saved;
                });
            } catch (DuplicateKeyException exception) {
                lastCollision = exception;
            }
        }
        throw new ShortCodeGenerationException(MAX_SHORT_CODE_ATTEMPTS, lastCollision);
    }

    @Override
    @Transactional
    public ShortLink updateStatus(String shortCode, ShortLinkStatus status) {
        return updateStatus(shortCode, status, null);
    }

    @Override
    @Transactional
    public ShortLink updateStatus(String shortCode, ShortLinkStatus status, String statusReason) {
        Objects.requireNonNull(status, "status must not be null");
        if (shortCode == null || shortCode.isBlank() || !shortCode.equals(shortCode.trim())) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        ShortLink existing = shortLinkMapper.selectByShortCode(shortCode);
        if (existing == null || !Objects.equals(shortCode, existing.getShortCode())) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        String normalizedReason = (statusReason == null || statusReason.isBlank()) ? null : statusReason.trim();
        shortLinkMapper.updateStatusByShortCode(shortCode, status, normalizedReason);
        ShortLink updated = shortLinkMapper.selectByShortCode(shortCode);
        eventPublisher.publishEvent(new ShortLinkStatusUpdatedEvent(updated.getShortCode()));
        return updated;
    }

    @Override
    @Transactional
    public List<String> batchSyncByBiz(String bizType, String bizId, BatchSyncShortLinkCommand command) {
        if (bizType == null || bizType.isBlank()) {
            throw new IllegalArgumentException("bizType must not be blank");
        }
        if (bizId == null || bizId.isBlank()) {
            throw new IllegalArgumentException("bizId must not be blank");
        }
        Objects.requireNonNull(command, "command must not be null");

        String normalizedBizType = bizType.trim();
        String normalizedBizId = bizId.trim();
        List<String> affectedCodes = shortLinkMapper.selectShortCodesByBizAndMaxSyncVersion(
                normalizedBizType,
                normalizedBizId,
                command.syncVersion()
        );
        if (affectedCodes == null || affectedCodes.isEmpty()) {
            return List.of();
        }

        shortLinkMapper.batchSyncByBiz(
                normalizedBizType,
                normalizedBizId,
                command.defaultStatus(),
                command.defaultStatusReason(),
                command.updateValidityWindow(),
                command.validFrom(),
                command.validUntil(),
                command.syncVersion()
        );

        for (BatchSyncShortLinkCommand.StatusGroupOverride override : command.overrides()) {
            if (override == null || override.shortCodes().isEmpty()) {
                continue;
            }
            List<String> codes = override.shortCodes();
            for (int start = 0; start < codes.size(); start += OVERRIDE_BATCH_SIZE) {
                int end = Math.min(start + OVERRIDE_BATCH_SIZE, codes.size());
                shortLinkMapper.batchUpdateStatusByBizAndShortCodes(
                        normalizedBizType,
                        normalizedBizId,
                        command.syncVersion(),
                        override.status(),
                        override.statusReason(),
                        codes.subList(start, end)
                );
            }
        }

        List<String> immutableAffected = List.copyOf(affectedCodes);
        // 在当前事务内携带预查短码发布批量同步事件，交由 AFTER_COMMIT 监听器无 DB 查询地批量失效 L2/L1 并广播。
        eventPublisher.publishEvent(new ShortLinkBatchSyncedEvent(
                normalizedBizType,
                normalizedBizId,
                immutableAffected,
                command.trigger()
        ));
        return immutableAffected;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ShortLink> findByShortCode(String shortCode) {
        if (shortCode == null || shortCode.isBlank()) {
            return Optional.empty();
        }
        ShortLink found = shortLinkMapper.selectByShortCode(shortCode);
        if (found == null || !Objects.equals(shortCode, found.getShortCode())) {
            return Optional.empty();
        }
        return Optional.of(found);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ShortLink> findShortCodePageAfterId(long afterId, int limit) {
        return shortLinkMapper.selectShortCodePageAfterId(afterId, limit);
    }
}
