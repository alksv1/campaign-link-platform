package com.alksv1.campaignlink.shortlink.controller;

import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyResponse;
import com.alksv1.campaignlink.common.contract.shortlink.CreateShortLinkRequest;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkResponse;
import com.alksv1.campaignlink.common.contract.shortlink.UpdateShortLinkStatusRequest;
import com.alksv1.campaignlink.common.contract.shortlink.UpdateTargetUrlRequest;
import com.alksv1.campaignlink.shortlink.service.ShortLinkService;
import com.alksv1.campaignlink.shortlink.web.RequestIdFilter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@Tag(name = "Internal Short Links", description = "Internal service-to-service API for short link management")
@RestController
@RequestMapping("/internal/v1/links")
public class InternalShortLinkController {

    private final ShortLinkService shortLinkService;

    public InternalShortLinkController(ShortLinkService shortLinkService) {
        this.shortLinkService = shortLinkService;
    }

    @Operation(
            summary = "Create short link (idempotent by requestId)",
            description = "Creates a short link or returns the existing persisted link on idempotent requestId replay. Consistently returns HTTP 201 Created."
    )
    @PostMapping
    public ResponseEntity<ApiResponse<ShortLinkResponse>> create(@Valid @RequestBody CreateShortLinkRequest request) {
        ShortLinkResponse created = shortLinkService.create(request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .location(URI.create("/internal/v1/links/" + created.shortCode()))
                .body(ApiResponse.ok(created, currentRequestId()));
    }

    @Operation(summary = "Get short link by shortCode")
    @GetMapping("/{shortCode}")
    public ResponseEntity<ApiResponse<ShortLinkResponse>> getByShortCode(@PathVariable String shortCode) {
        ShortLinkResponse link = shortLinkService.getByShortCode(shortCode);
        return ResponseEntity.ok(ApiResponse.ok(link, currentRequestId()));
    }

    @Operation(summary = "Hot-update target URL for a short link")
    @PutMapping("/{shortCode}/target-url")
    public ResponseEntity<ApiResponse<ShortLinkResponse>> updateTargetUrl(
            @PathVariable String shortCode,
            @Valid @RequestBody UpdateTargetUrlRequest request
    ) {
        ShortLinkResponse updated = shortLinkService.updateTargetUrl(shortCode, request.targetUrl());
        return ResponseEntity.ok(ApiResponse.ok(updated, currentRequestId()));
    }

    @Operation(summary = "Update link own status (ACTIVE or DISABLED) without modifying policyStatus")
    @PatchMapping("/{shortCode}/status")
    public ResponseEntity<ApiResponse<ShortLinkResponse>> updateStatus(
            @PathVariable String shortCode,
            @Valid @RequestBody UpdateShortLinkStatusRequest request
    ) {
        ShortLinkResponse updated = shortLinkService.updateStatus(shortCode, request.status());
        return ResponseEntity.ok(ApiResponse.ok(updated, currentRequestId()));
    }

    @Operation(summary = "Batch sync business policy status and optional validity window with monotonic syncVersion")
    @PostMapping("/batch-sync")
    public ResponseEntity<ApiResponse<BatchSyncPolicyResponse>> batchSyncPolicy(
            @Valid @RequestBody BatchSyncPolicyRequest request
    ) {
        BatchSyncPolicyResponse response = shortLinkService.batchSyncPolicy(request);
        return ResponseEntity.ok(ApiResponse.ok(response, currentRequestId()));
    }

    private static String currentRequestId() {
        return MDC.get(RequestIdFilter.MDC_KEY);
    }
}
