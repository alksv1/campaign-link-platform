package com.alksv1.campaignlink.trackinglink.controller;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkStatusUpdateRequest;
import com.alksv1.campaignlink.trackinglink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

@RestController
@RequestMapping("/api")
public class TrackingLinkController {

    private final TrackingLinkService service;

    public TrackingLinkController(TrackingLinkService service) {
        this.service = service;
    }

    @PostMapping("/campaigns/{campaignId}/tracking-links")
    public ResponseEntity<TrackingLinkResponse> create(
            @PathVariable @Positive long campaignId,
            @Valid @RequestBody TrackingLinkCreateRequest request
    ) {
        TrackingLinkResponse created = service.create(campaignId, request);
        return ResponseEntity.created(URI.create("/api/tracking-links/" + created.id())).body(created);
    }

    @GetMapping("/campaigns/{campaignId}/tracking-links")
    public List<TrackingLinkResponse> listByCampaignId(@PathVariable @Positive long campaignId) {
        return service.listByCampaignId(campaignId);
    }

    @GetMapping("/tracking-links/{id}")
    public TrackingLinkResponse getById(@PathVariable @Positive long id) {
        return service.getById(id);
    }

    @GetMapping("/tracking-links/code/{shortCode}")
    public TrackingLinkResponse getByShortCode(@PathVariable @NotBlank @Size(max = 64) String shortCode) {
        return service.getByShortCode(shortCode);
    }

    @PatchMapping("/tracking-links/{id}/status")
    public TrackingLinkResponse updateStatus(
            @PathVariable @Positive long id,
            @Valid @RequestBody TrackingLinkStatusUpdateRequest request
    ) {
        return service.updateStatus(id, request);
    }

    @ExceptionHandler(CampaignNotFoundException.class)
    public ProblemDetail handleCampaignNotFound(CampaignNotFoundException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
        problem.setProperty("code", "CAMPAIGN_NOT_FOUND");
        return problem;
    }

    @ExceptionHandler(TrackingLinkNotFoundException.class)
    public ProblemDetail handleTrackingLinkNotFound(TrackingLinkNotFoundException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
        problem.setProperty("code", "TRACKING_LINK_NOT_FOUND");
        return problem;
    }

    @ExceptionHandler(ShortCodeGenerationException.class)
    public ProblemDetail handleShortCodeGenerationFailed(ShortCodeGenerationException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, exception.getMessage());
        problem.setProperty("code", "SHORT_CODE_GENERATION_FAILED");
        return problem;
    }
}
