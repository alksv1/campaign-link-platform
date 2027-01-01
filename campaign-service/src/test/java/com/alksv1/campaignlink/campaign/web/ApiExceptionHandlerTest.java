package com.alksv1.campaignlink.campaign.web;

import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.nio.charset.StandardCharsets;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ApiExceptionHandlerTest.TestErrorController.class)
@Import(ApiExceptionHandlerTest.TestErrorController.class)
class ApiExceptionHandlerTest {
    @RestController
    @RequestMapping("/test/errors")
    static class TestErrorController {
        @GetMapping("/duplicate-key")
        String duplicateKey() {
            throw new DuplicateKeyException("duplicate short_code");
        }

        @GetMapping("/db-outage")
        String dbOutage() {
            throw new DataAccessResourceFailureException("mysql unreachable");
        }

        @GetMapping("/downstream/{status}")
        String downstream(@PathVariable int status) {
            HttpStatus httpStatus = HttpStatus.valueOf(status);
            if (httpStatus.is4xxClientError()) {
                throw HttpClientErrorException.create(
                        httpStatus, httpStatus.getReasonPhrase(), HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
            }
            throw HttpServerErrorException.create(
                    httpStatus, httpStatus.getReasonPhrase(), HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8);
        }

        @GetMapping("/downstream-io")
        String downstreamIo() {
            throw new ResourceAccessException("read timed out");
        }

        @GetMapping("/missing-param")
        String missingParam(@RequestParam String required) {
            return required;
        }

        @PostMapping(value = "/json", consumes = MediaType.APPLICATION_JSON_VALUE)
        String jsonOnly(@RequestBody String payload) {
            return payload;
        }

        @GetMapping("/unexpected")
        String unexpected() {
            throw new IllegalStateException("sensitive internal stack details");
        }
    }

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private JwtTokenCodec codec;

    @MockitoBean
    private StringRedisTemplate redis;

    @Test
    void mapsDatabaseDownstreamMvcAndUnexpectedErrorsToApiResponse() throws Exception {
        mvc.perform(get("/test/errors/duplicate-key").header("X-Request-Id", "trace-err"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_CONFLICT"))
                .andExpect(jsonPath("$.requestId").value("trace-err"));

        mvc.perform(get("/test/errors/db-outage"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        mvc.perform(get("/test/errors/downstream/400"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(get("/test/errors/downstream/404"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SHORT_LINK_NOT_FOUND"));

        mvc.perform(get("/test/errors/downstream/409"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_CONFLICT"));

        mvc.perform(get("/test/errors/downstream/401"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        mvc.perform(get("/test/errors/downstream/502"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        mvc.perform(get("/test/errors/downstream-io"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        mvc.perform(get("/test/errors/missing-param"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(delete("/test/errors/duplicate-key"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().exists(HttpHeaders.ALLOW))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(post("/test/errors/json").contentType(MediaType.TEXT_PLAIN).content("plain"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(get("/test/errors/no-such-route"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(get("/test/errors/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("Internal server error"));
    }
}
