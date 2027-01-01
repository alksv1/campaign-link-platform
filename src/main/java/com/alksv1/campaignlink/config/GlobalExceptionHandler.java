package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.exception.CampaignStateConflictException;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.shortlink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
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

    private static final String PROPERTY_CODE = "code";
    private static final String PROPERTY_ERRORS = "errors";

    @ExceptionHandler(CampaignNotFoundException.class)
    public ProblemDetail handleCampaignNotFound(CampaignNotFoundException exception) {
        return createProblemDetail(HttpStatus.NOT_FOUND, exception.getMessage(), "CAMPAIGN_NOT_FOUND");
    }

    @ExceptionHandler(CampaignStateConflictException.class)
    public ProblemDetail handleCampaignStateConflict(CampaignStateConflictException exception) {
        return createProblemDetail(HttpStatus.CONFLICT, exception.getMessage(), exception.getCode());
    }

    @ExceptionHandler(TrackingLinkNotFoundException.class)
    public ProblemDetail handleTrackingLinkNotFound(TrackingLinkNotFoundException exception) {
        return createProblemDetail(HttpStatus.NOT_FOUND, exception.getMessage(), "TRACKING_LINK_NOT_FOUND");
    }

    @ExceptionHandler(ShortLinkNotFoundException.class)
    public ProblemDetail handleShortLinkNotFound(ShortLinkNotFoundException exception) {
        return createProblemDetail(HttpStatus.NOT_FOUND, exception.getMessage(), "TRACKING_LINK_NOT_FOUND");
    }

    @ExceptionHandler(RedirectUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleRedirectUnavailable(RedirectUnavailableException exception) {
        ProblemDetail problem = createProblemDetail(HttpStatus.GONE, exception.getMessage(), exception.getCode());
        return ResponseEntity.status(HttpStatus.GONE)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .cacheControl(CacheControl.noStore())
                .body(problem);
    }

    @ExceptionHandler(RouteBacksourceOverloadedException.class)
    public ResponseEntity<ProblemDetail> handleRouteBacksourceOverloaded(RouteBacksourceOverloadedException exception) {
        log.debug(
                "路由回源限流触发快速降级返回 503: shortCode={}, retryAfterSeconds={}",
                exception.getShortCode(),
                exception.getRetryAfterSeconds()
        );
        ProblemDetail problem = createProblemDetail(
                HttpStatus.SERVICE_UNAVAILABLE,
                exception.getMessage(),
                exception.getCode()
        );
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(exception.getRetryAfterSeconds()))
                .cacheControl(CacheControl.noStore())
                .body(problem);
    }

    @ExceptionHandler(ShortCodeGenerationException.class)
    public ProblemDetail handleShortCodeGenerationFailed(ShortCodeGenerationException exception) {
        return createProblemDetail(HttpStatus.SERVICE_UNAVAILABLE, exception.getMessage(), "SHORT_CODE_GENERATION_FAILED");
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail handleMethodArgumentNotValid(MethodArgumentNotValidException exception) {
        ProblemDetail problem = createProblemDetail(HttpStatus.BAD_REQUEST, "请求参数校验失败", "VALIDATION_FAILED");
        Map<String, String> errors = new LinkedHashMap<>();
        for (FieldError fieldError : exception.getBindingResult().getFieldErrors()) {
            String message = resolveMessage(fieldError.getDefaultMessage(), "非法参数");
            mergeError(errors, fieldError.getField(), message);
        }
        for (ObjectError objectError : exception.getBindingResult().getGlobalErrors()) {
            String message = resolveMessage(objectError.getDefaultMessage(), "非法参数");
            mergeError(errors, objectError.getObjectName(), message);
        }
        if (!errors.isEmpty()) {
            problem.setProperty(PROPERTY_ERRORS, errors);
        }
        return problem;
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ProblemDetail handleHandlerMethodValidation(HandlerMethodValidationException exception) {
        ProblemDetail problem = createProblemDetail(HttpStatus.BAD_REQUEST, "请求参数校验失败", "VALIDATION_FAILED");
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
            mergeError(errors, key, resolveMessage(message, "非法参数"));
        }
        String crossParamMessage = exception.getCrossParameterValidationResults().stream()
                .map(MessageSourceResolvable::getDefaultMessage)
                .filter(StringUtils::hasText)
                .distinct()
                .collect(Collectors.joining("; "));
        if (StringUtils.hasText(crossParamMessage)) {
            mergeError(errors, "parameters", crossParamMessage);
        }
        if (!errors.isEmpty()) {
            problem.setProperty(PROPERTY_ERRORS, errors);
        }
        return problem;
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ProblemDetail handleConstraintViolation(ConstraintViolationException exception) {
        ProblemDetail problem = createProblemDetail(HttpStatus.BAD_REQUEST, "请求参数校验失败", "VALIDATION_FAILED");
        Map<String, String> errors = new LinkedHashMap<>();
        for (ConstraintViolation<?> violation : exception.getConstraintViolations()) {
            String key = extractLeafPropertyName(violation.getPropertyPath());
            String message = resolveMessage(violation.getMessage(), "非法参数");
            mergeError(errors, key, message);
        }
        if (!errors.isEmpty()) {
            problem.setProperty(PROPERTY_ERRORS, errors);
        }
        return problem;
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ProblemDetail handleHttpMessageNotReadable(HttpMessageNotReadableException exception) {
        return createProblemDetail(HttpStatus.BAD_REQUEST, "请求体缺失或格式不正确", "INVALID_REQUEST_BODY");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ProblemDetail handleMethodArgumentTypeMismatch(MethodArgumentTypeMismatchException exception) {
        String detail = StringUtils.hasText(exception.getName())
                ? "参数 '" + exception.getName() + "' 类型不正确"
                : "请求参数类型不正确";
        return createProblemDetail(HttpStatus.BAD_REQUEST, detail, "INVALID_PARAMETER");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ProblemDetail handleMissingServletRequestParameter(MissingServletRequestParameterException exception) {
        String detail = StringUtils.hasText(exception.getParameterName())
                ? "缺少必填请求参数 '" + exception.getParameterName() + "'"
                : "缺少必填请求参数";
        return createProblemDetail(HttpStatus.BAD_REQUEST, detail, "MISSING_PARAMETER");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleIllegalArgument(IllegalArgumentException exception) {
        String detail = resolveMessage(exception.getMessage(), "请求参数非法");
        return createProblemDetail(HttpStatus.BAD_REQUEST, detail, "INVALID_ARGUMENT");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ProblemDetail handleNoResourceFound(NoResourceFoundException exception) {
        return createProblemDetail(HttpStatus.NOT_FOUND, "请求的资源不存在", "RESOURCE_NOT_FOUND");
    }

    @ExceptionHandler(ErrorResponseException.class)
    public ResponseEntity<ProblemDetail> handleErrorResponseException(ErrorResponseException exception) {
        return ResponseEntity.status(exception.getStatusCode())
                .headers(exception.getHeaders())
                .body(exception.getBody());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpectedException(Exception exception) {
        if (exception instanceof ErrorResponse errorResponse) {
            return ResponseEntity.status(errorResponse.getStatusCode())
                    .headers(errorResponse.getHeaders())
                    .body(errorResponse.getBody());
        }
        log.error("未捕获的系统异常", exception);
        ProblemDetail problem = createProblemDetail(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "服务器内部错误，请稍后重试",
                "INTERNAL_SERVER_ERROR"
        );
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private static ProblemDetail createProblemDetail(HttpStatus status, String detail, String code) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty(PROPERTY_CODE, code);
        return problem;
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
