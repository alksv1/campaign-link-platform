package com.alksv1.campaignlink.common;

import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.api.InternalHeaders;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyResponse;
import com.alksv1.campaignlink.common.contract.shortlink.CreateShortLinkRequest;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.common.contract.shortlink.UpdateTargetUrlRequest;
import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import com.alksv1.campaignlink.common.event.ClickStatsBucketItem;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CommonContractsTest {

    @Test
    void constructsApiResponseAndErrorCodes() {
        ApiResponse<String> ok = ApiResponse.ok("payload", "req-1");
        assertThat(ok.code()).isEqualTo(ApiResponse.OK_CODE);
        assertThat(ok.message()).isEqualTo(ApiResponse.OK_MESSAGE);
        assertThat(ok.data()).isEqualTo("payload");
        assertThat(ok.requestId()).isEqualTo("req-1");
        assertThat(ok.timestamp()).isNotNull();

        ApiResponse<Void> okSimple = ApiResponse.ok(null);
        assertThat(okSimple.requestId()).isNull();

        ApiResponse<Void> errDefault = ApiResponse.error(ErrorCode.INTERNAL_AUTH_FAILED, "  ");
        assertThat(errDefault.code()).isEqualTo("INTERNAL_AUTH_FAILED");
        assertThat(errDefault.message()).isEqualTo(ErrorCode.INTERNAL_AUTH_FAILED.defaultMessage());
        assertThat(ErrorCode.INTERNAL_AUTH_FAILED.httpStatus()).isEqualTo(401);

        ApiResponse<Void> errCustom = ApiResponse.error(ErrorCode.SHORT_LINK_BLOCKED, "Blocked now", "req-2");
        assertThat(errCustom.code()).isEqualTo("SHORT_LINK_BLOCKED");
        assertThat(errCustom.message()).isEqualTo("Blocked now");
        assertThat(errCustom.requestId()).isEqualTo("req-2");

        assertThat(InternalHeaders.INTERNAL_TOKEN).isEqualTo("X-Internal-Token");
        assertThat(InternalHeaders.REQUEST_ID).isEqualTo("X-Request-Id");
        assertThat(InternalHeaders.USER_ID).isEqualTo("X-User-Id");
        assertThat(InternalHeaders.USERNAME).isEqualTo("X-Username");
    }

    @Test
    void resolvesRequestDefaultsAndWindowValidation() {
        LocalDateTime start = LocalDateTime.of(2026, 6, 1, 10, 0);
        LocalDateTime end = LocalDateTime.of(2026, 6, 2, 10, 0);

        CreateShortLinkRequest defaultsReq = new CreateShortLinkRequest(
                "req-1", null, "MARKETING", "camp-1", "https://example.com", start, end, null
        );
        assertThat(defaultsReq.resolvedAppId()).isEqualTo("default");
        assertThat(defaultsReq.resolvedStatus()).isEqualTo(ShortLinkStatus.ACTIVE);
        assertThat(defaultsReq.policyStatus()).isEqualTo(ShortLinkPolicyStatus.NORMAL);
        assertThat(defaultsReq.syncVersion()).isZero();
        assertThat(defaultsReq.isTargetUrlValid()).isTrue();
        assertThat(defaultsReq.isValidWindow()).isTrue();

        CreateShortLinkRequest customReq = new CreateShortLinkRequest(
                "req-2", " tenantA ", "MARKETING", "camp-1", "javascript:alert(1)", end, start,
                ShortLinkStatus.DISABLED, ShortLinkPolicyStatus.BLOCKED, end, start, 2L
        );
        assertThat(customReq.resolvedAppId()).isEqualTo("tenantA");
        assertThat(customReq.resolvedStatus()).isEqualTo(ShortLinkStatus.DISABLED);
        assertThat(customReq.policyStatus()).isEqualTo(ShortLinkPolicyStatus.BLOCKED);
        assertThat(customReq.syncVersion()).isEqualTo(2L);
        assertThat(customReq.isTargetUrlValid()).isFalse();
        assertThat(customReq.isValidWindow()).isFalse();
        assertThat(customReq.isPolicyWindowValid()).isFalse();

        UpdateTargetUrlRequest validUpdate = new UpdateTargetUrlRequest("https://example.com/v2");
        UpdateTargetUrlRequest invalidUpdate = new UpdateTargetUrlRequest("http://127.0.0.1/bad");
        assertThat(validUpdate.isTargetUrlValid()).isTrue();
        assertThat(invalidUpdate.isTargetUrlValid()).isFalse();

        BatchSyncPolicyRequest syncNoWindow = new BatchSyncPolicyRequest(
                " ", "MARKETING", "camp-1", 1L, ShortLinkPolicyStatus.BLOCKED, null, null
        );
        assertThat(syncNoWindow.resolvedAppId()).isEqualTo("default");
        assertThat(syncNoWindow.isValidWindow()).isTrue();

        BatchSyncPolicyRequest syncInvalidWindow = new BatchSyncPolicyRequest(
                "app1", "MARKETING", "camp-1", 2L, ShortLinkPolicyStatus.NORMAL, end, start
        );
        assertThat(syncInvalidWindow.resolvedAppId()).isEqualTo("app1");
        assertThat(syncInvalidWindow.isValidWindow()).isFalse();

        BatchSyncPolicyResponse syncResp = new BatchSyncPolicyResponse(3, true);
        assertThat(syncResp.affectedCount()).isEqualTo(3);
        assertThat(syncResp.applied()).isTrue();
    }

    @Test
    void validatesClickStatsAndPolicySyncEvents() {
        Instant now = Instant.parse("2026-06-15T04:12:00Z");
        LocalDateTime minuteWithSeconds = LocalDateTime.of(2026, 6, 15, 12, 10, 45);

        ClickStatsBucketItem item = new ClickStatsBucketItem("AbCd1234", "camp-1", minuteWithSeconds, null, " chrome ", 5L);
        assertThat(item.statMinute()).isEqualTo(LocalDateTime.of(2026, 6, 15, 12, 10, 0));
        assertThat(item.deviceType()).isEqualTo("UNKNOWN");
        assertThat(item.browserType()).isEqualTo("CHROME");

        ClickStatsBatchMessage batch = new ClickStatsBatchMessage("batch-1", "default", "MARKETING", now, List.of(item));
        assertThat(batch.items()).containsExactly(item);

        assertThatThrownBy(() -> new ClickStatsBucketItem(" ", "camp-1", minuteWithSeconds, "MOBILE", "CHROME", 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsBucketItem("AbCd1234", "camp-1", null, "MOBILE", "CHROME", 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsBucketItem("AbCd1234", "camp-1", minuteWithSeconds, "MOBILE", "CHROME", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsBatchMessage("batch-1", "default", "MARKETING", now, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsBatchMessage("batch-1", "default", "MARKETING", null, List.of(item)))
                .isInstanceOf(IllegalArgumentException.class);

        LocalDateTime start = LocalDateTime.of(2026, 6, 1, 0, 0);
        LocalDateTime end = LocalDateTime.of(2026, 6, 10, 0, 0);
        BizPolicySyncMessage syncMessage = new BizPolicySyncMessage(
                "evt-1", "default", "MARKETING", "camp-1", 1L, ShortLinkPolicyStatus.BLOCKED, start, end, now
        );
        assertThat(syncMessage.syncVersion()).isEqualTo(1L);

        assertThatThrownBy(() -> new BizPolicySyncMessage(
                "evt-1", "default", "MARKETING", "camp-1", 0L, ShortLinkPolicyStatus.BLOCKED, null, null, now
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BizPolicySyncMessage(
                "evt-1", "default", "MARKETING", "camp-1", 1L, null, null, null, now
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BizPolicySyncMessage(
                "evt-1", "default", "MARKETING", "camp-1", 1L, ShortLinkPolicyStatus.NORMAL, end, start, now
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BizPolicySyncMessage(
                "evt-1", "default", "MARKETING", "camp-1", 1L, ShortLinkPolicyStatus.NORMAL, null, null, null
        )).isInstanceOf(IllegalArgumentException.class);
    }
}
