package com.alksv1.campaignlink.shortlink.entity;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkResponse;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteSnapshot;

import java.time.LocalDateTime;

public class ShortLink {

    private Long id;
    private String requestId;
    private String shortCode;
    private String targetUrl;
    private String status;
    private String policyStatus;
    private LocalDateTime validFrom;
    private LocalDateTime validUntil;
    private String appId;
    private String bizType;
    private String bizId;
    private long syncVersion;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public String getShortCode() {
        return shortCode;
    }

    public void setShortCode(String shortCode) {
        this.shortCode = shortCode;
    }

    public String getTargetUrl() {
        return targetUrl;
    }

    public void setTargetUrl(String targetUrl) {
        this.targetUrl = targetUrl;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getPolicyStatus() {
        return policyStatus;
    }

    public void setPolicyStatus(String policyStatus) {
        this.policyStatus = policyStatus;
    }

    public LocalDateTime getValidFrom() {
        return validFrom;
    }

    public void setValidFrom(LocalDateTime validFrom) {
        this.validFrom = validFrom;
    }

    public LocalDateTime getValidUntil() {
        return validUntil;
    }

    public void setValidUntil(LocalDateTime validUntil) {
        this.validUntil = validUntil;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public String getBizType() {
        return bizType;
    }

    public void setBizType(String bizType) {
        this.bizType = bizType;
    }

    public String getBizId() {
        return bizId;
    }

    public void setBizId(String bizId) {
        this.bizId = bizId;
    }

    public long getSyncVersion() {
        return syncVersion;
    }

    public void setSyncVersion(long syncVersion) {
        this.syncVersion = syncVersion;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public ShortLinkResponse toResponse() {
        return new ShortLinkResponse(
                id,
                requestId,
                shortCode,
                targetUrl,
                ShortLinkStatus.valueOf(status),
                ShortLinkPolicyStatus.valueOf(policyStatus),
                validFrom,
                validUntil,
                appId,
                bizType,
                bizId,
                syncVersion,
                createdAt,
                updatedAt
        );
    }

    public RouteSnapshot toRouteSnapshot() {
        return new RouteSnapshot(
                shortCode,
                targetUrl,
                ShortLinkStatus.valueOf(status),
                ShortLinkPolicyStatus.valueOf(policyStatus),
                validFrom,
                validUntil,
                appId,
                bizType,
                bizId
        );
    }
}
