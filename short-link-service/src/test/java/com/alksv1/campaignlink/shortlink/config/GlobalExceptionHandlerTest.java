package com.alksv1.campaignlink.shortlink.config;

import com.alksv1.campaignlink.shortlink.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.shortlink.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.shortlink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Set;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:global_exception_handler_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "management.health.redis.enabled=false",
        "short-link.cache.bloom.warmup-on-startup=false"
})
@AutoConfigureMockMvc
class GlobalExceptionHandlerTest {

    @TestConfiguration
    static class TestErrorControllerConfig {

        @RestController
        @RequestMapping("/test/errors")
        static class TestErrorController {

            private final Validator validator;

            TestErrorController(Validator validator) {
                this.validator = validator;
            }

            @GetMapping("/missing-param")
            String missingParam(@RequestParam String requiredParam) {
                return requiredParam;
            }

            @GetMapping("/type-mismatch/{id}")
            String typeMismatch(@PathVariable Long id) {
                return String.valueOf(id);
            }

            @GetMapping("/method-validation")
            String methodValidation(@RequestParam @Min(1) int page) {
                return String.valueOf(page);
            }

            @GetMapping("/illegal-argument")
            String illegalArgument() {
                throw new IllegalArgumentException("Invalid filter parameter");
            }

            @GetMapping("/constraint-violation")
            String constraintViolation() {
                Set<ConstraintViolation<SampleInput>> violations = validator.validate(new SampleInput("   "));
                throw new ConstraintViolationException(violations);
            }

            @GetMapping("/not-found")
            String notFound() {
                throw new ShortLinkNotFoundException("NoSuch01");
            }

            @GetMapping("/blocked")
            String blocked() {
                throw RedirectUnavailableException.blocked();
            }

            @GetMapping("/expired")
            String expired() {
                throw RedirectUnavailableException.expired(LocalDateTime.of(2026, 6, 1, 0, 0));
            }

            @GetMapping("/overloaded")
            String overloaded() {
                throw new RouteBacksourceOverloadedException("HotCode1", 3);
            }

            @GetMapping("/gen-failed")
            String genFailed() {
                throw new ShortCodeGenerationException(5, new RuntimeException("collision"));
            }

            @GetMapping("/unexpected")
            String unexpected() {
                throw new IllegalStateException("Sensitive internal DB failure");
            }
        }

        record SampleInput(@NotBlank String channel) {
        }
    }

    @Autowired
    private MockMvc mvc;

    @Test
    void translatesAllExceptionTypesToConsistentApiResponse() throws Exception {
        mvc.perform(get("/test/errors/missing-param"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(get("/test/errors/type-mismatch/not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(get("/test/errors/method-validation").param("page", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.data.page").exists());

        mvc.perform(get("/test/errors/illegal-argument"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message").value("Invalid filter parameter"));

        mvc.perform(get("/test/errors/constraint-violation"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.data.channel").exists());

        mvc.perform(get("/test/errors/not-found"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SHORT_LINK_NOT_FOUND"));

        mvc.perform(get("/test/errors/blocked"))
                .andExpect(status().isGone())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.code").value("SHORT_LINK_BLOCKED"));

        mvc.perform(get("/test/errors/expired"))
                .andExpect(status().isGone())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.code").value("SHORT_LINK_EXPIRED"));

        mvc.perform(get("/test/errors/overloaded"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "3"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.code").value("REDIRECT_UNAVAILABLE"));

        mvc.perform(get("/test/errors/gen-failed"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("REDIRECT_UNAVAILABLE"));

        mvc.perform(get("/test/errors/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("Internal server error"));

        mvc.perform(delete("/test/errors/not-found"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(get("/definitely-does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SHORT_LINK_NOT_FOUND"));
    }
}
