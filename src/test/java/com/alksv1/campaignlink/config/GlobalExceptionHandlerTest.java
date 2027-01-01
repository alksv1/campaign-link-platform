package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:global_exception_handler_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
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

            @GetMapping("/illegal-argument")
            String illegalArgument() {
                throw new IllegalArgumentException("不支持的筛选参数");
            }

            @GetMapping("/constraint-violation")
            String constraintViolation() {
                Set<ConstraintViolation<SampleInput>> violations = validator.validate(new SampleInput("   "));
                throw new ConstraintViolationException(violations);
            }

            @GetMapping("/unexpected")
            String unexpected() {
                throw new IllegalStateException("SQL error: SELECT secret_token FROM internal_table [com.alksv1.InternalDao]");
            }

            @GetMapping("/redirect-unavailable")
            String redirectUnavailable() {
                throw RedirectUnavailableException.forStatus(ShortLinkStatus.DISABLED, "CAMPAIGN_PAUSED");
            }

            @GetMapping("/backsource-overloaded")
            String backsourceOverloaded() {
                throw new RouteBacksourceOverloadedException("Busy0001", 3);
            }
        }

        record SampleInput(@NotBlank String channel) {
        }
    }

    @Autowired
    private MockMvc mvc;

    @Test
    void returns400InvalidRequestBodyForMalformedJsonOrInvalidDateOrEmptyBody() throws Exception {
        mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{invalid-json"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST_BODY"))
                .andExpect(jsonPath("$.detail").isNotEmpty());

        mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"测试活动","startAt":"not-a-valid-datetime"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST_BODY"));

        mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST_BODY"));
    }

    @Test
    void returns400InvalidParameterForPathVariableTypeMismatch() throws Exception {
        mvc.perform(get("/api/campaigns/not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"))
                .andExpect(jsonPath("$.detail").value(containsString("id")));
    }

    @Test
    void returns400ValidationFailedWithFieldErrorsForInvalidRequestDto() throws Exception {
        mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"   ","status":"UNKNOWN","startAt":"2026-05-02T00:00:00","endAt":"2026-05-01T00:00:00"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.name").isNotEmpty())
                .andExpect(jsonPath("$.errors.status").isNotEmpty())
                .andExpect(jsonPath("$.errors.timeRangeValid").value("结束时间必须晚于开始时间"));
    }

    @Test
    void returns400ValidationFailedForHandlerMethodAndConstraintViolations() throws Exception {
        mvc.perform(get("/api/campaigns/0"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.id").isNotEmpty());

        mvc.perform(get("/test/errors/constraint-violation"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.channel").isNotEmpty());
    }

    @Test
    void returns400ForMissingRequestParameterAndIllegalArgument() throws Exception {
        mvc.perform(get("/test/errors/missing-param"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("MISSING_PARAMETER"))
                .andExpect(jsonPath("$.detail").value(containsString("requiredParam")));

        mvc.perform(get("/test/errors/illegal-argument"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.detail").value("不支持的筛选参数"));
    }

    @Test
    void returns500InternalServerErrorWithoutLeakingInternalDetails() throws Exception {
        mvc.perform(get("/test/errors/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(jsonPath("$.detail").value("服务器内部错误，请稍后重试"))
                .andExpect(content().string(not(containsString("secret_token"))))
                .andExpect(content().string(not(containsString("internal_table"))))
                .andExpect(content().string(not(containsString("InternalDao"))))
                .andExpect(content().string(not(containsString("IllegalStateException"))));
    }

    @Test
    void preserves404And405ForMissingStaticResourcesAndUnsupportedMethods() throws Exception {
        mvc.perform(get("/non-existent-endpoint"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        mvc.perform(delete("/api/campaigns"))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    void returns410WithNoStoreAndProblemDetailForRedirectUnavailable() throws Exception {
        mvc.perform(get("/test/errors/redirect-unavailable"))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.title").value("Gone"))
                .andExpect(jsonPath("$.status").value(410))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_PAUSED"))
                .andExpect(jsonPath("$.detail").value("活动已暂停，当前状态为 PAUSED"));
    }

    @Test
    void returns503WithRetryAfterNoStoreAndProblemDetailForBacksourceOverloaded() throws Exception {
        mvc.perform(get("/test/errors/backsource-overloaded"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "3"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.title").value("Service Unavailable"))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.code").value(RouteBacksourceOverloadedException.ERROR_CODE))
                .andExpect(jsonPath("$.detail").value(RouteBacksourceOverloadedException.DEFAULT_MESSAGE));
    }
}
