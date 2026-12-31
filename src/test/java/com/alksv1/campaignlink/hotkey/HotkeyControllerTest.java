package com.alksv1.campaignlink.hotkey;

import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.controller.HotkeyController;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.model.HotkeyState;
import com.alksv1.campaignlink.hotkey.model.HotkeyStatus;
import com.alksv1.campaignlink.hotkey.service.HotkeyDetector;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(HotkeyController.class)
@Import(HotkeyControllerTest.TestConfig.class)
class HotkeyControllerTest {

    static class TestConfig {
        @org.springframework.context.annotation.Bean
        HotkeyProperties hotkeyProperties() {
            return HotkeyProperties.defaults();
        }
    }

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private HotkeyDetector hotkeyDetector;

    @MockitoBean
    private HotkeyPromotionManager hotkeyPromotionManager;

    @Test
    void returnsHotkeysWithDefaultLimitCombiningDetectorTopKAndPromotionStates() throws Exception {
        Instant promotedAt = Instant.parse("2026-06-15T10:00:00Z");
        Instant coolingStartedAt = Instant.parse("2026-06-15T10:00:20Z");

        when(hotkeyDetector.topK(20)).thenReturn(List.of(
                new HotkeyEntry("HotKey01", 520L),
                new HotkeyEntry("ColdKy01", 45L)
        ));
        when(hotkeyPromotionManager.statusOf("HotKey01")).thenReturn(Optional.of(
                new HotkeyStatus("HotKey01", 520L, HotkeyState.HOT_L1, promotedAt, null, promotedAt)
        ));
        when(hotkeyPromotionManager.statusOf("ColdKy01")).thenReturn(Optional.empty());
        when(hotkeyPromotionManager.activeAndCoolingStatuses()).thenReturn(List.of(
                new HotkeyStatus("HotKey01", 520L, HotkeyState.HOT_L1, promotedAt, null, promotedAt),
                new HotkeyStatus("CoolKy01", 0L, HotkeyState.COOLING, promotedAt, coolingStartedAt, coolingStartedAt)
        ));
        when(hotkeyPromotionManager.activeHotCount()).thenReturn(1);
        when(hotkeyPromotionManager.coolingCount()).thenReturn(1);

        mvc.perform(get("/api/hotkeys"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.promotionEnabled").value(true))
                .andExpect(jsonPath("$.promoteThreshold").value(200))
                .andExpect(jsonPath("$.demoteThreshold").value(100))
                .andExpect(jsonPath("$.hotL1LogicalTtlSeconds").value(120))
                .andExpect(jsonPath("$.activeHotCount").value(1))
                .andExpect(jsonPath("$.coolingCount").value(1))
                .andExpect(jsonPath("$.hotkeys.length()").value(3))
                .andExpect(jsonPath("$.hotkeys[0].shortCode").value("HotKey01"))
                .andExpect(jsonPath("$.hotkeys[0].estimatedCount").value(520))
                .andExpect(jsonPath("$.hotkeys[0].state").value("HOT_L1"))
                .andExpect(jsonPath("$.hotkeys[0].promotedAt").value("2026-06-15T10:00:00Z"))
                .andExpect(jsonPath("$.hotkeys[0].coolingStartedAt").value(nullValue()))
                .andExpect(jsonPath("$.hotkeys[1].shortCode").value("ColdKy01"))
                .andExpect(jsonPath("$.hotkeys[1].estimatedCount").value(45))
                .andExpect(jsonPath("$.hotkeys[1].state").value("COLD"))
                .andExpect(jsonPath("$.hotkeys[1].promotedAt").value(nullValue()))
                .andExpect(jsonPath("$.hotkeys[2].shortCode").value("CoolKy01"))
                .andExpect(jsonPath("$.hotkeys[2].estimatedCount").value(0))
                .andExpect(jsonPath("$.hotkeys[2].state").value("COOLING"))
                .andExpect(jsonPath("$.hotkeys[2].promotedAt").value("2026-06-15T10:00:00Z"))
                .andExpect(jsonPath("$.hotkeys[2].coolingStartedAt").value("2026-06-15T10:00:20Z"));

        verify(hotkeyDetector).topK(20);
    }

    @Test
    void respectsCustomLimitParameter() throws Exception {
        when(hotkeyDetector.topK(2)).thenReturn(List.of(
                new HotkeyEntry("Top00001", 900L),
                new HotkeyEntry("Top00002", 400L)
        ));
        when(hotkeyPromotionManager.statusOf("Top00001")).thenReturn(Optional.empty());
        when(hotkeyPromotionManager.statusOf("Top00002")).thenReturn(Optional.empty());
        when(hotkeyPromotionManager.activeHotCount()).thenReturn(0);
        when(hotkeyPromotionManager.coolingCount()).thenReturn(0);

        mvc.perform(get("/api/hotkeys").param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hotkeys.length()").value(2))
                .andExpect(jsonPath("$.hotkeys[0].shortCode").value("Top00001"))
                .andExpect(jsonPath("$.hotkeys[1].shortCode").value("Top00002"));

        verify(hotkeyDetector).topK(2);
    }

    @Test
    void rejectsOutOfRangeAndMalformedLimitWithBadRequest() throws Exception {
        mvc.perform(get("/api/hotkeys").param("limit", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mvc.perform(get("/api/hotkeys").param("limit", "-5"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mvc.perform(get("/api/hotkeys").param("limit", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mvc.perform(get("/api/hotkeys").param("limit", "not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"));
    }
}
