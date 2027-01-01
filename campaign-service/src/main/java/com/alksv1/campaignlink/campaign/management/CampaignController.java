package com.alksv1.campaignlink.campaign.management;

import com.alksv1.campaignlink.campaign.web.RequestIdFilter;
import com.alksv1.campaignlink.common.api.ApiResponse;
import jakarta.validation.Valid;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/campaigns")
public class CampaignController {
    private final CampaignService campaigns;

    public CampaignController(CampaignService campaigns) {
        this.campaigns = campaigns;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Campaign> create(@RequestBody @Valid Campaign.Input input) {
        return ApiResponse.ok(campaigns.create(input), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @GetMapping
    public ApiResponse<List<Campaign>> list() {
        return ApiResponse.ok(campaigns.list(), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @GetMapping("/{id}")
    public ApiResponse<Campaign> find(@PathVariable long id) {
        return ApiResponse.ok(campaigns.find(id), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @PutMapping("/{id}")
    public ApiResponse<Campaign> update(@PathVariable long id, @RequestBody @Valid Campaign.Input input) {
        return ApiResponse.ok(campaigns.update(id, input), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @PostMapping("/{id}/block")
    public ApiResponse<Campaign> block(@PathVariable long id) {
        return ApiResponse.ok(campaigns.setBlocked(id, true), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @PostMapping("/{id}/unblock")
    public ApiResponse<Campaign> unblock(@PathVariable long id) {
        return ApiResponse.ok(campaigns.setBlocked(id, false), MDC.get(RequestIdFilter.MDC_KEY));
    }
}
