package com.alksv1.campaignlink.campaign.web;

import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.api.ErrorCode;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiResponse<Void>> domain(ApiException failure) {
        return error(failure.code().httpStatus(), failure.code());
    }

    @ExceptionHandler({IllegalArgumentException.class, MethodArgumentNotValidException.class,
            HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiResponse<Void>> invalid() {
        return error(400, ErrorCode.INVALID_REQUEST);
    }

    @ExceptionHandler({DataAccessException.class, RestClientException.class})
    ResponseEntity<ApiResponse<Void>> unavailable() {
        return error(503, ErrorCode.INTERNAL_ERROR);
    }

    private ResponseEntity<ApiResponse<Void>> error(int status, ErrorCode code) {
        return ResponseEntity.status(status).body(ApiResponse.error(code, null, MDC.get(RequestIdFilter.MDC_KEY)));
    }
}
