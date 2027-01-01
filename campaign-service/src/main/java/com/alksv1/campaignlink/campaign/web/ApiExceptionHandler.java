package com.alksv1.campaignlink.campaign.web;

import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.api.ErrorCode;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiResponse<Void>> domain(ApiException failure) {
        return error(failure.code().httpStatus(), failure.code(), null, null);
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<ApiResponse<Void>> duplicateKey(DuplicateKeyException failure) {
        log.warn("Duplicate key conflict", failure);
        return error(409, ErrorCode.CAMPAIGN_CONFLICT, null, null);
    }

    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentNotValidException.class,
            HandlerMethodValidationException.class, ConstraintViolationException.class,
            HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, MissingRequestHeaderException.class})
    ResponseEntity<ApiResponse<Void>> invalid(Exception failure) {
        log.debug("Invalid request: {}", failure.getMessage());
        return error(400, ErrorCode.INVALID_REQUEST, null, null);
    }

    @ExceptionHandler(RestClientResponseException.class)
    ResponseEntity<ApiResponse<Void>> downstreamResponse(RestClientResponseException failure) {
        int status = failure.getStatusCode().value();
        if (status == 400 || status == 422) {
            log.warn("Downstream short-link rejected request with HTTP {}", status, failure);
            return error(400, ErrorCode.INVALID_REQUEST, null, null);
        }
        if (status == 404) {
            log.warn("Downstream short-link returned HTTP 404", failure);
            return error(404, ErrorCode.SHORT_LINK_NOT_FOUND, null, null);
        }
        if (status == 409) {
            log.warn("Downstream short-link returned HTTP 409", failure);
            return error(409, ErrorCode.CAMPAIGN_CONFLICT, null, null);
        }
        log.error("Downstream short-link call failed with HTTP {}", status, failure);
        return error(503, ErrorCode.INTERNAL_ERROR, null, null);
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ApiResponse<Void>> dataAccess(DataAccessException failure) {
        log.error("Data access failure", failure);
        return error(503, ErrorCode.INTERNAL_ERROR, null, null);
    }

    @ExceptionHandler(RestClientException.class)
    ResponseEntity<ApiResponse<Void>> downstreamUnavailable(RestClientException failure) {
        log.error("Downstream short-link communication failed", failure);
        return error(503, ErrorCode.INTERNAL_ERROR, null, null);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiResponse<Void>> unexpected(Exception failure) {
        if (failure instanceof ErrorResponse errorResponse) {
            int status = errorResponse.getStatusCode().value();
            if (errorResponse.getStatusCode().is4xxClientError()) {
                log.debug("Request failed with HTTP {}: {}", status, failure.getMessage());
                return error(status, ErrorCode.INVALID_REQUEST, errorResponse.getBody().getDetail(),
                        errorResponse.getHeaders());
            }
            log.error("Unhandled MVC error response with HTTP {}", status, failure);
            return error(status, ErrorCode.INTERNAL_ERROR, null, errorResponse.getHeaders());
        }
        log.error("Unhandled server exception", failure);
        return error(500, ErrorCode.INTERNAL_ERROR, null, null);
    }

    private ResponseEntity<ApiResponse<Void>> error(int status, ErrorCode code, String message, HttpHeaders headers) {
        var builder = ResponseEntity.status(status);
        if (headers != null && !headers.isEmpty()) {
            builder.headers(headers);
        }
        return builder.contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(code, message, MDC.get(RequestIdFilter.MDC_KEY)));
    }
}
