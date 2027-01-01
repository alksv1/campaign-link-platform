package com.alksv1.campaignlink.campaign.link;

import com.alksv1.campaignlink.campaign.web.RequestIdFilter;
import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.contract.shortlink.UpdateShortLinkStatusRequest;
import com.alksv1.campaignlink.common.contract.shortlink.UpdateTargetUrlRequest;
import jakarta.validation.Valid;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class CampaignLinkController {
    private final CampaignLinkService links;

    public CampaignLinkController(CampaignLinkService links) {
        this.links = links;
    }

    @PostMapping("/campaigns/{campaignId}/links")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<CampaignLink> create(@PathVariable long campaignId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody CampaignLink.Input input) {
        return ApiResponse.ok(links.create(campaignId, key, input), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @GetMapping("/campaigns/{campaignId}/links")
    public ApiResponse<List<CampaignLink>> list(@PathVariable long campaignId) {
        return ApiResponse.ok(links.list(campaignId), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @PutMapping("/links/{code}/target-url")
    public ApiResponse<CampaignLink> target(@PathVariable String code, @Valid @RequestBody UpdateTargetUrlRequest input) {
        return ApiResponse.ok(links.updateTarget(code, input.targetUrl()), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @PatchMapping("/links/{code}/status")
    public ApiResponse<CampaignLink> status(@PathVariable String code,
            @Valid @RequestBody UpdateShortLinkStatusRequest input) {
        return ApiResponse.ok(links.updateStatus(code, input.status()), MDC.get(RequestIdFilter.MDC_KEY));
    }
}
