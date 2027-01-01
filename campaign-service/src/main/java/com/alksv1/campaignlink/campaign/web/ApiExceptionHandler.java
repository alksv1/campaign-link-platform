package com.alksv1.campaignlink.campaign.web;

import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.api.ErrorCode;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.util.StringUtils;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.ErrorResponse;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiResponse<Void>> domain(ApiException failure) {
        return error(failure.code().httpStatus(), failure.code(), failure.getMessage());
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<ApiResponse<Void>> duplicateKey(DuplicateKeyException failure) {
        log.warn("Duplicate key conflict: requestId={}", currentRequestId(), failure);
        return error(HttpStatus.CONFLICT.value(), ErrorCode.CAMPAIGN_CONFLICT, "Resource already exists");
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiResponse<Map<String, String>>> methodArgumentNotValid(
            MethodArgumentNotValidException failure
    ) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (FieldError fieldError : failure.getBindingResult().getFieldErrors()) {
            mergeError(errors, fieldError.getField(),
                    resolveMessage(fieldError.getDefaultMessage(), "Invalid parameter"));
        }
        for (ObjectError objectError : failure.getBindingResult().getGlobalErrors()) {
            mergeError(errors, objectError.getObjectName(),
                    resolveMessage(objectError.getDefaultMessage(), "Invalid parameter"));
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(
                        ErrorCode.INVALID_REQUEST,
                        "Request validation failed",
                        errors.isEmpty() ? null : errors,
                        currentRequestId()
                ));
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<ApiResponse<Map<String, String>>> handlerMethodValidation(
            HandlerMethodValidationException failure
    ) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (ParameterValidationResult result : failure.getParameterValidationResults()) {
            String parameterName = result.getMethodParameter().getParameterName();
            String key = StringUtils.hasText(parameterName)
                    ? parameterName
                    : "arg" + result.getMethodParameter().getParameterIndex();
            String message = result.getResolvableErrors().stream()
                    .map(MessageSourceResolvable::getDefaultMessage)
                    .filter(StringUtils::hasText)
                    .distinct()
                    .collect(Collectors.joining("; "));
            mergeError(errors, key, resolveMessage(message, "Invalid parameter"));
        }
        String crossParamMessage = failure.getCrossParameterValidationResults().stream()
                .map(MessageSourceResolvable::getDefaultMessage)
                .filter(StringUtils::hasText)
                .distinct()
                .collect(Collectors.joining("; "));
        if (StringUtils.hasText(crossParamMessage)) {
            mergeError(errors, "parameters", crossParamMessage);
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(
                        ErrorCode.INVALID_REQUEST,
                        "Request validation failed",
                        errors.isEmpty() ? null : errors,
                        currentRequestId()
                ));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<ApiResponse<Map<String, String>>> constraintViolation(ConstraintViolationException failure) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (ConstraintViolation<?> violation : failure.getConstraintViolations()) {
            mergeError(errors, extractLeafPropertyName(violation.getPropertyPath()),
                    resolveMessage(violation.getMessage(), "Invalid parameter"));
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(
                        ErrorCode.INVALID_REQUEST,
                        "Request validation failed",
                        errors.isEmpty() ? null : errors,
                        currentRequestId()
                ));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiResponse<Void>> messageNotReadable(HttpMessageNotReadableException failure) {
        return error(HttpStatus.BAD_REQUEST.value(), ErrorCode.INVALID_REQUEST, "Malformed or missing request body");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<ApiResponse<Void>> missingParameter(MissingServletRequestParameterException failure) {
        String detail = StringUtils.hasText(failure.getParameterName())
                ? "Missing required parameter '" + failure.getParameterName() + "'"
                : "Missing required request parameter";
        return error(HttpStatus.BAD_REQUEST.value(), ErrorCode.INVALID_REQUEST, detail);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ApiResponse<Void>> typeMismatch(MethodArgumentTypeMismatchException failure) {
        String detail = StringUtils.hasText(failure.getName())
                ? "Parameter '" + failure.getName() + "' has an invalid type"
                : "Invalid request parameter type";
        return error(HttpStatus.BAD_REQUEST.value(), ErrorCode.INVALID_REQUEST, detail);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiResponse<Void>> illegalArgument(IllegalArgumentException failure) {
        return error(HttpStatus.BAD_REQUEST.value(), ErrorCode.INVALID_REQUEST,
                resolveMessage(failure.getMessage(), ErrorCode.INVALID_REQUEST.defaultMessage()));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiResponse<Void>> noResourceFound(NoResourceFoundException failure) {
        return error(HttpStatus.NOT_FOUND.value(), ErrorCode.INVALID_REQUEST, "Requested resource not found");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ApiResponse<Void>> methodNotSupported(HttpRequestMethodNotSupportedException failure) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .headers(failure.getHeaders())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.INVALID_REQUEST,
                        resolveMessage(failure.getMessage(), "Request method not supported"),
                        currentRequestId()));
    }

    @ExceptionHandler(RestClientResponseException.class)
    ResponseEntity<ApiResponse<Void>> downstreamResponse(RestClientResponseException failure) {
        HttpStatusCode statusCode = failure.getStatusCode();
        int status = statusCode.value();
        if (status == HttpStatus.UNAUTHORIZED.value() || status == HttpStatus.FORBIDDEN.value()) {
            log.error("Downstream authentication failure: status={}, requestId={}", status, currentRequestId(), failure);
            return error(HttpStatus.BAD_GATEWAY.value(), ErrorCode.INTERNAL_ERROR, "Downstream service error");
        }
        if (statusCode.is4xxClientError()) {
            log.warn("Downstream client error: status={}, requestId={}", status, currentRequestId(), failure);
            ErrorCode code = mapDownstream4xxCode(status);
            return error(status, code, code.defaultMessage());
        }
        log.error("Downstream server error: status={}, requestId={}", status, currentRequestId(), failure);
        int responseStatus = statusCode.is5xxServerError() ? status : HttpStatus.SERVICE_UNAVAILABLE.value();
        return error(responseStatus, ErrorCode.INTERNAL_ERROR, "Downstream service error");
    }

    @ExceptionHandler(RestClientException.class)
    ResponseEntity<ApiResponse<Void>> downstreamUnavailable(RestClientException failure) {
        log.error("Downstream client call failed: requestId={}", currentRequestId(), failure);
        return error(HttpStatus.SERVICE_UNAVAILABLE.value(), ErrorCode.INTERNAL_ERROR,
                "Downstream service unavailable");
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ApiResponse<Void>> dataAccessUnavailable(DataAccessException failure) {
        log.error("Data access failure: requestId={}", currentRequestId(), failure);
        return error(HttpStatus.SERVICE_UNAVAILABLE.value(), ErrorCode.INTERNAL_ERROR,
                "Service temporarily unavailable");
    }

    @ExceptionHandler(ErrorResponseException.class)
    ResponseEntity<ApiResponse<Void>> errorResponse(ErrorResponseException failure) {
        return handleErrorResponse(failure, failure);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiResponse<Void>> unexpected(Exception failure) {
        if (failure instanceof ErrorResponse errorResponse) {
            return handleErrorResponse(errorResponse, failure);
        }
        log.error("Unhandled system exception: requestId={}", currentRequestId(), failure);
        return error(HttpStatus.INTERNAL_SERVER_ERROR.value(), ErrorCode.INTERNAL_ERROR,
                ErrorCode.INTERNAL_ERROR.defaultMessage());
    }

    private ResponseEntity<ApiResponse<Void>> handleErrorResponse(ErrorResponse errorResponse, Exception failure) {
        HttpStatusCode statusCode = errorResponse.getStatusCode();
        ErrorCode code = statusCode.is4xxClientError() ? ErrorCode.INVALID_REQUEST : ErrorCode.INTERNAL_ERROR;
        if (statusCode.is5xxServerError()) {
            log.error("Unhandled HTTP {} error: requestId={}", statusCode.value(), currentRequestId(), failure);
        }
        return ResponseEntity.status(statusCode)
                .headers(errorResponse.getHeaders())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(code, errorResponse.getBody().getDetail(), currentRequestId()));
    }

    private static ErrorCode mapDownstream4xxCode(int status) {
        if (status == HttpStatus.NOT_FOUND.value()) {
            return ErrorCode.SHORT_LINK_NOT_FOUND;
        }
        if (status == HttpStatus.CONFLICT.value()) {
            return ErrorCode.CAMPAIGN_CONFLICT;
        }
        return ErrorCode.INVALID_REQUEST;
    }

    private ResponseEntity<ApiResponse<Void>> error(int status, ErrorCode code, String message) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(code, message, currentRequestId()));
    }

    private static String currentRequestId() {
        return MDC.get(RequestIdFilter.MDC_KEY);
    }

    private static String resolveMessage(String message, String fallback) {
        return StringUtils.hasText(message) ? message : fallback;
    }

    private static void mergeError(Map<String, String> errors, String key, String message) {
        errors.merge(key, message,
                (existing, incoming) -> existing.contains(incoming) ? existing : existing + "; " + incoming);
    }

    private static String extractLeafPropertyName(Path propertyPath) {
        if (propertyPath == null) {
            return "parameter";
        }
        String last = null;
        for (Path.Node node : propertyPath) {
            if (StringUtils.hasText(node.getName())) {
                last = node.getName();
            }
        }
        return last != null ? last : "parameter";
    }
}
