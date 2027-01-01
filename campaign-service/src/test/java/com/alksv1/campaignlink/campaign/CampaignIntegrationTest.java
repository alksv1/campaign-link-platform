package com.alksv1.campaignlink.campaign;

import com.alksv1.campaignlink.campaign.auth.AdminMapper;
import com.alksv1.campaignlink.campaign.link.CampaignLink;
import com.alksv1.campaignlink.campaign.link.CampaignLinkService;
import com.alksv1.campaignlink.campaign.link.LinkBindings;
import com.alksv1.campaignlink.campaign.link.LinkMapper;
import com.alksv1.campaignlink.campaign.link.ShortLinkInternalClient;
import com.alksv1.campaignlink.campaign.management.Campaign;
import com.alksv1.campaignlink.campaign.management.CampaignService;
import com.alksv1.campaignlink.campaign.outbox.OutboxRelayScheduler;
import com.alksv1.campaignlink.campaign.stats.ClickStatsService;
import com.alksv1.campaignlink.campaign.web.ApiException;
import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.auth.JwtClaims;
import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import com.alksv1.campaignlink.common.contract.shortlink.*;
import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import com.alksv1.campaignlink.common.event.ClickStatsBucketItem;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static com.alksv1.campaignlink.campaign.management.Campaign.Status.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:campaign;MODE=MySQL",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign.policy-sync.poll-ms=3600000",
        "campaign.auth.bootstrap.enabled=true",
        "campaign.auth.bootstrap.username=admin",
        "campaign.auth.bootstrap.password=secret"
})
@AutoConfigureMockMvc
class CampaignIntegrationTest {
    private static final String CODE = "AbCd1234";
    private static final String URL = "https://example.com/path";
    private static final String API = "/api/v1/campaigns";
    private static final LocalDateTime START = LocalDateTime.parse("2026-03-10T10:15");
    private static final CampaignLink.Input INPUT = new CampaignLink.Input("  WeChat ", URL, null, null);

    @Autowired MockMvc mvc;
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;
    @Autowired CampaignService campaigns;
    @Autowired CampaignLinkService links;
    @Autowired LinkMapper linkMapper;
    @Autowired ClickStatsService stats;
    @Autowired JwtTokenCodec codec;
    @Autowired OutboxRelayScheduler relay;
    @Autowired TransactionTemplate tx;
    @Autowired MeterRegistry metrics;
    @Autowired AdminMapper admins;
    @MockitoBean ShortLinkInternalClient client;
    @MockitoBean StringRedisTemplate redis;
    @MockitoBean(name = "policyExecutor") ThreadPoolTaskExecutor executor;

    private String auth;
    private long id;

    @BeforeEach
    void prepare() {
        jdbc.update("DELETE FROM click_stats_minute");
        jdbc.update("DELETE FROM click_batch_dedup");
        jdbc.update("DELETE FROM campaign_link");
        jdbc.update("DELETE FROM outbox_event");
        jdbc.update("DELETE FROM campaign");
        relay.refreshCounts();
        Instant now = Instant.now();
        auth = "Bearer " + codec.sign(new JwtClaims("test", 1L, "admin", now, now.plusSeconds(60)));
        id = campaigns.create(input(ACTIVE)).id();
    }

    private Campaign.Input input(Campaign.Status status) {
        return new Campaign.Input("launch", null, status, START, START.plusDays(10));
    }

    private ShortLinkResponse remote(CreateShortLinkRequest request, String code) {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        return new ShortLinkResponse(1L, request.requestId(), code, request.targetUrl(), request.status(),
                request.policyStatus(), request.validFrom(), request.validUntil(), request.policyValidFrom(),
                request.policyValidUntil(), request.appId(), request.bizType(), request.bizId(),
                request.syncVersion(), START, START);
    }

    @Test
    void bootstrapsBcryptAndChecksLogin() throws Exception {
        assertThat(admins.find("admin").passwordHash()).startsWith("$2");
        mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content("""
                                {"username":"admin","password":"secret"}
                                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.data.accessToken").isString());
        mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content("""
                                {"username":"admin","password":"wrong"}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void campaignRoutesPersistAndDispatchOnlyEffectiveChanges() throws Exception {
        mvc.perform(post(API).header("Authorization", auth).contentType("application/json")
                        .content("{\"name\":\"new\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.status").value("DRAFT"));
        mvc.perform(get(API).header("Authorization", auth)).andExpect(jsonPath("$.data.length()").value(2));
        mvc.perform(get(API + "/" + id).header("Authorization", auth)).andExpect(jsonPath("$.data.id").value(id));
        mvc.perform(put(API + "/" + id).header("Authorization", auth).contentType("application/json")
                        .content("""
                                {"name":"renamed","startTime":"2026-03-10T10:15","endTime":"2026-03-20T10:15"}
                                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.syncVersion").value(0));
        verifyNoInteractions(client);
        mvc.perform(post(API + "/" + id + "/block").header("Authorization", auth))
                .andExpect(jsonPath("$.data.status").value("BLOCKED"))
                .andExpect(jsonPath("$.data.syncVersion").value(1));
        assertThat(campaigns.setBlocked(id, true).syncVersion()).isOne();
        mvc.perform(put(API + "/" + id).header("Authorization", auth).contentType("application/json")
                        .content("""
                                {"name":"bypass","status":"ACTIVE"}
                                """))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CAMPAIGN_CONFLICT"));
        assertThat(campaigns.find(id).status()).isEqualTo(BLOCKED);
        mvc.perform(post(API + "/" + id + "/unblock").header("Authorization", auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("PAUSED"))
                .andExpect(jsonPath("$.data.syncVersion").value(1));
        mvc.perform(put(API + "/" + id).header("Authorization", auth).contentType("application/json")
                        .content("""
                                {"name":"renamed","status":"ACTIVE",
                                 "startTime":"2026-03-10T10:15","endTime":"2026-03-20T10:15"}
                                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.syncVersion").value(2));
        assertThat(campaigns.update(id, new Campaign.Input("open", null, ACTIVE, null, null)).syncVersion())
                .isEqualTo(3);
        relay.refreshCounts();
        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(3);
        relay.poll();
        verify(client).sync(new BatchSyncPolicyRequest("default", "MARKETING", Long.toString(id), 1L,
                ShortLinkPolicyStatus.BLOCKED, START, START.plusDays(10)));
        verify(client).sync(new BatchSyncPolicyRequest("default", "MARKETING", Long.toString(id), 2L,
                ShortLinkPolicyStatus.NORMAL, START, START.plusDays(10)));
        verify(client).sync(new BatchSyncPolicyRequest("default", "MARKETING", Long.toString(id), 3L,
                ShortLinkPolicyStatus.NORMAL, null, null));
        verify(client, times(3)).sync(any());
        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = Campaign.Status.class, names = {"DRAFT", "PAUSED"})
    void unblockingInactiveCampaignKeepsLinksBlocked(Campaign.Status status) {
        long campaignId = campaigns.create(input(status)).id();
        assertThat(campaigns.setBlocked(campaignId, true).status()).isEqualTo(BLOCKED);

        Campaign unblocked = campaigns.setBlocked(campaignId, false);

        assertThat(unblocked.status()).isEqualTo(PAUSED);
        assertThat(unblocked.policy()).isEqualTo(ShortLinkPolicyStatus.BLOCKED);
        assertThat(unblocked.syncVersion()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isZero();
    }

    @Test
    void rollsBackCampaignAndOutboxTogetherAndDispatchesAfterCommit() {
        tx.executeWithoutResult(status -> {
            campaigns.setBlocked(id, true);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isOne();
            verify(executor, never()).execute(any(Runnable.class));
            status.setRollbackOnly();
        });
        assertThat(campaigns.find(id).status()).isEqualTo(ACTIVE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isZero();
        var task = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        campaigns.setBlocked(id, true);
        verify(executor).execute(task.capture());
        task.getValue().run();
        task.getValue().run();
        verify(client).sync(any());
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_event", String.class)).isEqualTo("PUBLISHED");
    }

    @Test
    void backsOffThenMarksDeadAndStopsRetrying() {
        campaigns.setBlocked(id, true);
        jdbc.update("UPDATE outbox_event SET max_retries = 2");
        doThrow(new IllegalStateException("x".repeat(600))).when(client).sync(any());
        relay.poll();
        assertThat(jdbc.queryForObject("SELECT retry_count FROM outbox_event", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_event", String.class)).hasSize(512);
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_event", String.class)).isEqualTo("PENDING");
        jdbc.update("UPDATE outbox_event SET next_retry_at = '2000-01-01 00:00:00'");
        relay.poll();
        relay.poll();
        verify(client, times(2)).sync(any());
        assertThat(metrics.get("campaign.outbox.dead").gauge().value()).isOne();
        assertThat(jdbc.queryForObject("SELECT retry_count FROM outbox_event", Integer.class)).isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(value = Campaign.Status.class, names = {"DRAFT", "PAUSED"})
    void createsLinksWithCurrentCampaignPolicyAndVersion(Campaign.Status status) {
        campaigns.update(id, input(status));
        when(client.create(any())).thenAnswer(i -> remote(i.getArgument(0), CODE));

        links.create(id, "key", INPUT);

        verify(client).create(new CreateShortLinkRequest("key", "default", "MARKETING", Long.toString(id),
                URL, null, null, ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.BLOCKED,
                START, START.plusDays(10), 1L));
        assertThat(campaigns.find(id).syncVersion()).isOne();
        relay.poll();
        verify(client).sync(new BatchSyncPolicyRequest("default", "MARKETING", Long.toString(id), 1L,
                ShortLinkPolicyStatus.BLOCKED, START, START.plusDays(10)));
    }

    @Test
    void returnsCommittedRetryInsteadOfDisablingItAfterTransactionFailure() {
        when(client.create(any())).thenAnswer(i -> remote(i.getArgument(0), CODE));
        var failedTransaction = mock(TransactionTemplate.class);
        when(failedTransaction.execute(any())).thenAnswer(invocation -> {
            // Commit the competing request before the first caller observes its failure.
            links.create(id, "race", INPUT);
            throw new IllegalStateException("transaction failed");
        });
        var first = new CampaignLinkService(campaigns, linkMapper, client, failedTransaction,
                new LinkBindings(linkMapper), "default");

        var winner = first.create(id, "race", INPUT);

        assertThat(links.list(id)).containsExactly(winner);
        assertThat(winner.status()).isEqualTo(ShortLinkStatus.ACTIVE);
        verify(client, never()).updateStatus(any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = Campaign.Status.class, names = {"BLOCKED", "ENDED"})
    void concurrentClosureCompensatesAfterRollback(Campaign.Status status) {
        when(client.create(any())).thenAnswer(invocation -> {
            campaigns.update(id, input(status));
            return remote(invocation.getArgument(0), CODE);
        });
        when(client.updateStatus(CODE, ShortLinkStatus.DISABLED)).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return null;
        });
        assertThatThrownBy(() -> links.create(id, null, INPUT)).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(ErrorCode.CAMPAIGN_CONFLICT));
        verify(client).updateStatus(CODE, ShortLinkStatus.DISABLED);
        assertThat(links.list(id)).isEmpty();
    }

    @Test
    void failedDisableAfterConcurrentBlockEnqueuesFreshPolicy() {
        when(client.create(any())).thenAnswer(invocation -> {
            campaigns.setBlocked(id, true);
            return remote(invocation.getArgument(0), CODE);
        });
        when(client.updateStatus(CODE, ShortLinkStatus.DISABLED)).thenThrow(new IllegalStateException("offline"));
        assertThatThrownBy(() -> links.create(id, null, INPUT)).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(ErrorCode.CAMPAIGN_CONFLICT));
        assertThat(campaigns.find(id).syncVersion()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event", Long.class)).isEqualTo(2);
        assertThat(links.list(id)).isEmpty();
    }

    @Test
    void rejectsRemoteReplayForAnotherCampaignWithoutDisablingItsLink() {
        var other = new CreateShortLinkRequest("shared", "default", "MARKETING", "other", URL,
                null, null, ShortLinkStatus.ACTIVE);
        when(client.create(any())).thenReturn(remote(other, CODE));
        assertThatThrownBy(() -> links.create(id, "shared", INPUT)).isInstanceOf(ApiException.class);
        verify(client, never()).updateStatus(any(), any());
        assertThat(links.list(id)).isEmpty();
    }

    @Test
    void staleCreationSynchronizesCurrentStateAndReplaysWithoutRpc() {
        when(client.create(any())).thenAnswer(invocation -> {
            campaigns.update(id, new Campaign.Input("pause", null, PAUSED, START.plusDays(1), null));
            return remote(invocation.getArgument(0), CODE);
        });
        var input = new CampaignLink.Input(INPUT.channel(), URL, null, START.plusDays(2));
        var saved = links.create(id, "key", input);
        assertThat(saved.validFrom()).isNull();
        assertThat(saved.validUntil()).isEqualTo(input.validUntil());
        assertThat(saved.channel()).isEqualTo("WeChat");
        assertThat(links.create(id, "key", INPUT)).isEqualTo(saved);
        assertThat(links.list(id)).containsExactly(saved);
        assertThatThrownBy(() -> links.create(id + 1, "key", INPUT)).isInstanceOf(ApiException.class);
        verify(client).create(any());
        assertThat(campaigns.find(id).syncVersion()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event", Long.class)).isEqualTo(2);
    }

    @Test
    void duplicateCodeCompensationCannotMaskPersistenceFailure() {
        when(client.create(any())).thenAnswer(i -> remote(i.getArgument(0), CODE));
        links.create(id, "key", INPUT);
        when(client.updateStatus(CODE, ShortLinkStatus.DISABLED)).thenThrow(new IllegalStateException("offline"));
        assertThatThrownBy(() -> links.create(id, "other", INPUT)).isInstanceOf(DataIntegrityViolationException.class);
        verify(client).updateStatus(CODE, ShortLinkStatus.DISABLED);
    }

    @Test
    void linkRoutesUpdateRemoteFirstAndReadLocally() throws Exception {
        String path = API + "/" + id + "/links";
        String link = "/api/v1/links/" + CODE;
        when(client.create(any())).thenAnswer(i -> remote(i.getArgument(0), CODE));
        mvc.perform(post(path).header("Authorization", auth).contentType("application/json")
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com"}
                                """))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.shortCode").value(CODE));
        var updated = new ShortLinkResponse(1L, "key", CODE, URL, ShortLinkStatus.DISABLED,
                ShortLinkPolicyStatus.NORMAL, null, null, START, START.plusDays(10),
                "default", "MARKETING", "1", 0, START, START);
        when(client.updateTarget(CODE, URL)).thenReturn(updated);
        when(client.updateStatus(CODE, ShortLinkStatus.DISABLED)).thenReturn(updated);
        mvc.perform(put(link + "/target-url").header("Authorization", auth).contentType("application/json")
                        .content("{\"targetUrl\":\"" + URL + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.targetUrl").value(URL));
        mvc.perform(patch(link + "/status").header("Authorization", auth).contentType("application/json")
                        .content("{\"status\":\"DISABLED\"}"))
                .andExpect(jsonPath("$.data.status").value("DISABLED"));
        mvc.perform(get(path).header("Authorization", auth)).andExpect(jsonPath("$.data[0].status").value("DISABLED"));
        assertThatThrownBy(() -> links.updateTarget(CODE, "http://localhost")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> links.updateTarget("unknown", URL)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> links.create(id, null, new CampaignLink.Input(" ", URL, null, null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retriesTimedOutCreationWithTheOriginalRequestIdAndBindsOnlyOnce() throws Exception {
        when(client.create(any()))
                .thenThrow(new ResourceAccessException("Timed out waiting for the short code"))
                .thenAnswer(call -> remote(call.getArgument(0), CODE));
        String path = API + "/" + id + "/links";
        String body = """
                {"channel":"wechat","targetUrl":"https://example.com/path"}
                """;

        mvc.perform(post(path).header("Authorization", auth).header("Idempotency-Key", "retry-create")
                        .contentType("application/json").content(body))
                .andExpect(status().isServiceUnavailable());
        assertThat(links.list(id)).isEmpty();

        mvc.perform(post(path).header("Authorization", auth).header("Idempotency-Key", "retry-create")
                        .contentType("application/json").content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.shortCode").value(CODE));
        verify(client, times(2)).create(argThat(request -> "retry-create".equals(request.requestId())));
        assertThat(links.list(id)).extracting(CampaignLink::shortCode).containsExactly(CODE);
    }

    @Test
    void failedTargetUpdateLeavesTheDisplayedUrlUnchanged() throws Exception {
        when(client.create(any())).thenAnswer(call -> remote(call.getArgument(0), CODE));
        links.create(id, "create", INPUT);
        when(client.updateTarget(CODE, "https://example.com/new"))
                .thenThrow(new ResourceAccessException("Short-link service unavailable"));

        mvc.perform(put("/api/v1/links/{code}/target-url", CODE)
                        .header("Authorization", auth).contentType("application/json")
                        .content("""
                                {"targetUrl":"https://example.com/new"}
                                """))
                .andExpect(status().isServiceUnavailable());

        mvc.perform(get(API + "/" + id + "/links").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].targetUrl").value(URL));
    }

    @Test
    void adjacentTrendWindowsCountTheBoundaryMinuteExactlyOnce() throws Exception {
        when(client.create(any())).thenAnswer(call -> remote(call.getArgument(0), CODE));
        links.create(id, "create", INPUT);
        var before = new ClickStatsBucketItem(CODE, Long.toString(id), START, "mobile", "wechat", 3);
        var boundary = new ClickStatsBucketItem(CODE, Long.toString(id), START.plusMinutes(1), "mobile", "wechat", 7);
        stats.consume(new ClickStatsBatchMessage("adjacent", "default", "MARKETING", Instant.now(),
                List.of(before, boundary)));

        String trend = API + "/" + id + "/stats/trend";
        mvc.perform(get(trend).header("Authorization", auth)
                        .param("from", START.toString()).param("to", START.plusMinutes(1).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalClicks").value(3));
        mvc.perform(get(trend).header("Authorization", auth)
                        .param("from", START.plusMinutes(1).toString()).param("to", START.plusMinutes(2).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalClicks").value(7));
    }

    @Test
    void aggregationFailureRollsBackBatchClaim() {
        when(client.create(any())).thenAnswer(i -> remote(i.getArgument(0), CODE));
        links.create(id, "one", INPUT);
        var huge = new ClickStatsBucketItem(CODE, "" + id, START, "mobile", "wechat", Long.MAX_VALUE);
        var batch = new ClickStatsBatchMessage("overflow", "default", "MARKETING", Instant.now(), List.of(huge, huge));
        assertThatThrownBy(() -> stats.consume(batch)).isInstanceOf(ArithmeticException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM click_batch_dedup", Long.class)).isZero();
    }

    @Test
    void deduplicatesAndUpsertsMultiDimensionalStats() throws Exception {
        when(client.create(any())).thenAnswer(i -> remote(i.getArgument(0), CODE))
                .thenAnswer(i -> remote(i.getArgument(0), "abcd1234"));
        links.create(id, "one", INPUT);
        links.create(id, "two", new CampaignLink.Input("douyin", URL, null, null));
        var mobile = new ClickStatsBucketItem(CODE, "" + id, START, "mobile", "wechat", 3);
        var desktop = new ClickStatsBucketItem(CODE, "" + id, START.plusMinutes(2), "desktop", "chrome", 2);
        var missing = new ClickStatsBucketItem("Missing1", "" + id, START, null, null, 99);
        var batch = new ClickStatsBatchMessage("one", "default", "MARKETING", Instant.now(),
                List.of(desktop, mobile, missing, mobile));
        stats.consume(batch);
        stats.consume(batch);
        stats.consume(new ClickStatsBatchMessage("two", "default", "MARKETING", Instant.now(), List.of(desktop)));
        String path = API + "/" + id + "/stats";
        String range = "?from=2026-03-10T10:15&to=2026-03-10T10:18&channel=wechat&shortCode=" + CODE;
        mvc.perform(get(path).header("Authorization", auth)).andExpect(jsonPath("$.data.totalClicks").value(10))
                .andExpect(jsonPath("$.data.channels[0].channel").value("WeChat"));
        mvc.perform(get(path + "/links").header("Authorization", auth))
                .andExpect(jsonPath("$.data.links[0].clicks").value(10))
                .andExpect(jsonPath("$.data.links[1].clicks").value(0));
        mvc.perform(get(path + "/trend" + range).header("Authorization", auth))
                .andExpect(jsonPath("$.data.points[0].clicks").value(6))
                .andExpect(jsonPath("$.data.points[1].clicks").value(4));
        mvc.perform(get(path + "/trend" + range + "&granularity=HOUR").header("Authorization", auth))
                .andExpect(jsonPath("$.data.points[0].clicks").value(10));
        mvc.perform(get(path + "/breakdown" + range.replace("10:18", "10:17")).header("Authorization", auth))
                .andExpect(jsonPath("$.data.totalClicks").value(6))
                .andExpect(jsonPath("$.data.deviceStats[0].deviceType").value("MOBILE"))
                .andExpect(jsonPath("$.data.browserStats[0].browserType").value("WECHAT"));
        mvc.perform(get(path + "/trend").header("Authorization", auth)).andExpect(status().isOk());
        mvc.perform(get(path + "/breakdown").header("Authorization", auth)).andExpect(status().isOk());
        mvc.perform(get(path + "/trend?from=2026-01-01T00:00&to=2026-01-09T00:00").header("Authorization", auth))
                .andExpect(status().isBadRequest());
        mvc.perform(get(path + "/breakdown?from=2026-01-01T00:00&to=2026-05-01T00:00").header("Authorization", auth))
                .andExpect(status().isBadRequest());
    }

    @Test
    void statsEndpointsReturn404ForMissingCampaign() throws Exception {
        String missing = API + "/999999/stats";
        for (String endpoint : List.of(missing, missing + "/links", missing + "/trend", missing + "/breakdown")) {
            mvc.perform(get(endpoint).header("Authorization", auth))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"));
        }
    }

    @Test
    void configuresHikariPoolAndMySqlSocketTimeouts() {
        assertThat(dataSource).isInstanceOf(HikariDataSource.class);
        var hikari = (HikariDataSource) dataSource;
        assertThat(hikari.getPoolName()).isEqualTo("campaign-hikari");
        assertThat(hikari.getMaximumPoolSize()).isEqualTo(20);
        assertThat(hikari.getMinimumIdle()).isEqualTo(5);
        assertThat(hikari.getConnectionTimeout()).isEqualTo(3000L);
        assertThat(hikari.getValidationTimeout()).isEqualTo(2000L);
        assertThat(hikari.getIdleTimeout()).isEqualTo(300_000L);
        assertThat(hikari.getMaxLifetime()).isEqualTo(1_800_000L);
        assertThat(String.valueOf(hikari.getDataSourceProperties().get("connectTimeout"))).isEqualTo("2000");
        assertThat(String.valueOf(hikari.getDataSourceProperties().get("socketTimeout"))).isEqualTo("5000");
    }
}
