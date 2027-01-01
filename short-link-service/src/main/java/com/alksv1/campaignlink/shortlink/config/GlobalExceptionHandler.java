package com.alksv1.campaignlink.shortlink.config;

import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.shortlink.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.shortlink.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.shortlink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.shortlink.web.RequestIdFilter;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.util.StringUtils;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.ErrorResponse;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ShortLinkNotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleShortLinkNotFound(ShortLinkNotFoundException exception) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.SHORT_LINK_NOT_FOUND, exception.getMessage(), currentRequestId()));
    }

    @ExceptionHandler(RedirectUnavailableException.class)
    public ResponseEntity<ApiResponse<Void>> handleRedirectUnavailable(RedirectUnavailableException exception) {
        return ResponseEntity.status(HttpStatus.GONE)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.error(exception.getErrorCode(), exception.getMessage(), currentRequestId()));
    }

    @ExceptionHandler(RouteBacksourceOverloadedException.class)
    public ResponseEntity<ApiResponse<Void>> handleRouteBacksourceOverloaded(
            RouteBacksourceOverloadedException exception
    ) {
        log.debug(
                "Route backsource limiter triggered fast 503 degradation: shortCode={}, retryAfterSeconds={}",
                exception.getShortCode(),
                exception.getRetryAfterSeconds()
        );
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(exception.getRetryAfterSeconds()))
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.error(ErrorCode.REDIRECT_UNAVAILABLE, exception.getMessage(), currentRequestId()));
    }

    @ExceptionHandler(ShortCodeGenerationException.class)
    public ResponseEntity<ApiResponse<Void>> handleShortCodeGenerationFailed(ShortCodeGenerationException exception) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.REDIRECT_UNAVAILABLE, exception.getMessage(), currentRequestId()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Map<String, String>>> handleMethodArgumentNotValid(
            MethodArgumentNotValidException exception
    ) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (FieldError fieldError : exception.getBindingResult().getFieldErrors()) {
            String message = resolveMessage(fieldError.getDefaultMessage(), "Invalid parameter");
            mergeError(errors, fieldError.getField(), message);
        }
        for (ObjectError objectError : exception.getBindingResult().getGlobalErrors()) {
            String message = resolveMessage(objectError.getDefaultMessage(), "Invalid parameter");
            mergeError(errors, objectError.getObjectName(), message);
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
    public ResponseEntity<ApiResponse<Map<String, String>>> handleHandlerMethodValidation(
            HandlerMethodValidationException exception
    ) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (ParameterValidationResult result : exception.getParameterValidationResults()) {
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
        String crossParamMessage = exception.getCrossParameterValidationResults().stream()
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
    public ResponseEntity<ApiResponse<Map<String, String>>> handleConstraintViolation(
            ConstraintViolationException exception
    ) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (ConstraintViolation<?> violation : exception.getConstraintViolations()) {
            String key = extractLeafPropertyName(violation.getPropertyPath());
            String message = resolveMessage(violation.getMessage(), "Invalid parameter");
            mergeError(errors, key, message);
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
    public ResponseEntity<ApiResponse<Void>> handleHttpMessageNotReadable(HttpMessageNotReadableException exception) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.INVALID_REQUEST, "Malformed or missing request body", currentRequestId()));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentTypeMismatch(
            MethodArgumentTypeMismatchException exception
    ) {
        String detail = StringUtils.hasText(exception.getName())
                ? "Parameter '" + exception.getName() + "' has an invalid type"
                : "Invalid request parameter type";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.INVALID_REQUEST, detail, currentRequestId()));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingServletRequestParameter(
            MissingServletRequestParameterException exception
    ) {
        String detail = StringUtils.hasText(exception.getParameterName())
                ? "Missing required parameter '" + exception.getParameterName() + "'"
                : "Missing required request parameter";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.INVALID_REQUEST, detail, currentRequestId()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalArgument(IllegalArgumentException exception) {
        String detail = resolveMessage(exception.getMessage(), "Invalid request argument");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.INVALID_REQUEST, detail, currentRequestId()));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResourceFound(NoResourceFoundException exception) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.SHORT_LINK_NOT_FOUND, "Requested resource not found", currentRequestId()));
    }

    @ExceptionHandler(ErrorResponseException.class)
    public ResponseEntity<ApiResponse<Void>> handleErrorResponseException(ErrorResponseException exception) {
        ErrorCode code = exception.getStatusCode().is4xxClientError()
                ? ErrorCode.INVALID_REQUEST
                : ErrorCode.INTERNAL_ERROR;
        String detail = exception.getBody().getDetail();
        return ResponseEntity.status(exception.getStatusCode())
                .headers(exception.getHeaders())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(code, detail, currentRequestId()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpectedException(Exception exception) {
        if (exception instanceof ErrorResponse errorResponse) {
            ErrorCode code = errorResponse.getStatusCode().is4xxClientError()
                    ? ErrorCode.INVALID_REQUEST
                    : ErrorCode.INTERNAL_ERROR;
            return ResponseEntity.status(errorResponse.getStatusCode())
                    .headers(errorResponse.getHeaders())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiResponse.error(code, errorResponse.getBody().getDetail(), currentRequestId()));
        }
        log.error("Unhandled system exception", exception);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(ErrorCode.INTERNAL_ERROR, "Internal server error", currentRequestId()));
    }

    private static String currentRequestId() {
        return MDC.get(RequestIdFilter.MDC_KEY);
    }

    private static String resolveMessage(String message, String fallback) {
        return StringUtils.hasText(message) ? message : fallback;
    }

    private static void mergeError(Map<String, String> errors, String key, String message) {
        errors.merge(key, message, (existing, incoming) -> existing.contains(incoming) ? existing : existing + "; " + incoming);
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
