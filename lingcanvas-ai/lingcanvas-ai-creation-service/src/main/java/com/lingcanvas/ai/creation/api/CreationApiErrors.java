package com.lingcanvas.ai.creation.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.lingcanvas.ai.trade.Trade;
import jakarta.servlet.http.HttpServletResponse;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice(annotations = CreationApi.class)
@Order(0)
public class CreationApiErrors extends ResponseEntityExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(CreationApiErrors.class);
    private record BusinessError(int status, String message) {}
    private static final Map<String, BusinessError> PUBLIC_ERRORS = Map.ofEntries(
            Map.entry("MODEL_UNAVAILABLE", new BusinessError(404, "该模型当前不可用。")),
            Map.entry("TASK_NOT_FOUND", new BusinessError(404, "未找到该任务。")),
            Map.entry("ASSET_NOT_FOUND", new BusinessError(404, "未找到该作品。")),
            Map.entry("INSUFFICIENT_CREDITS", new BusinessError(409, "可用点数不足。")),
            Map.entry("TRIAL_LIMIT", new BusinessError(409, "试用额度不足。")),
            Map.entry("IDEMPOTENCY_CONFLICT", new BusinessError(409, "该请求编号已用于不同的输入。")),
            Map.entry("PROMPT_TOO_LONG", new BusinessError(400, "描述超过模型长度限制。")),
            Map.entry("INVALID_TASK_INPUT", new BusinessError(400, "创作参数无效。")),
            Map.entry("INVALID_REQUEST_ID", new BusinessError(400, "请求编号无效。")));

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ErrorBody(String code, String message, Map<String, ?> details, String traceId) {}

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Object> business(ApiException error, ServletWebRequest request) {
        var headers = new HttpHeaders();
        if (error.status == HttpStatus.TOO_MANY_REQUESTS) {
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(error.retryAfterSeconds));
        }
        return respond(error, headers, error.status, error.code, error.getMessage(), error.details, request);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Object> invalid(IllegalArgumentException error, ServletWebRequest request) {
        return respond(error, HttpHeaders.EMPTY, HttpStatus.BAD_REQUEST, null, null, null, request);
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, QueryTimeoutException.class, RestClientException.class})
    ResponseEntity<Object> unavailable(RuntimeException error, ServletWebRequest request) {
        return respond(error, HttpHeaders.EMPTY, HttpStatus.SERVICE_UNAVAILABLE, null, null, null, request);
    }

    @ExceptionHandler(CannotCreateTransactionException.class)
    ResponseEntity<Object> transactionUnavailable(CannotCreateTransactionException error, ServletWebRequest request) {
        for (Throwable cause = error.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof DataAccessResourceFailureException || cause instanceof QueryTimeoutException
                    || cause instanceof SQLTransientConnectionException || cause instanceof SQLNonTransientConnectionException
                    || cause instanceof SQLTimeoutException
                    || (cause instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08"))) {
                return unavailable(error, request);
            }
        }
        return unexpected(error, request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unexpected(Exception error, ServletWebRequest request) {
        return respond(error, HttpHeaders.EMPTY, HttpStatus.INTERNAL_SERVER_ERROR, null, null, null, request);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception error, Object body, HttpHeaders headers,
                                                              HttpStatusCode status, WebRequest webRequest) {
        if (error instanceof MissingRequestHeaderException missing && Trade.USER.equalsIgnoreCase(missing.getHeaderName())) {
            status = HttpStatus.UNAUTHORIZED;
        }
        if (error instanceof ResponseStatusException business && business.getReason() != null) {
            var allowed = PUBLIC_ERRORS.get(business.getReason());
            if (allowed != null && allowed.status() == status.value()) {
                return respond(error, headers, status, business.getReason(), allowed.message(), null, (ServletWebRequest) webRequest);
            }
        }
        return respond(error, headers, status, null, null, null, (ServletWebRequest) webRequest);
    }

    private ResponseEntity<Object> respond(Exception error, HttpHeaders originalHeaders, HttpStatusCode status,
            String code, String message, Map<String, ?> details, ServletWebRequest request) {
        HttpServletResponse response = request.getResponse();
        String traceId = (String) request.getRequest().getAttribute(CreationTraceFilter.ATTRIBUTE);
        if (error instanceof AsyncRequestNotUsableException || (response != null && response.isCommitted())) {
            LOG.warn("Creation response interrupted traceId={} type={}", traceId, error.getClass().getSimpleName());
            throw new IllegalStateException("Creation response interrupted", error);
        }
        if (status.is5xxServerError()) {
            LOG.error("Creation request failed traceId={} status={} type={}", traceId, status.value(),
                    error.getClass().getSimpleName());
        }
        var headers = new HttpHeaders();
        headers.putAll(originalHeaders);
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (status.value() == 429 && !headers.containsKey(HttpHeaders.RETRY_AFTER)) headers.set(HttpHeaders.RETRY_AFTER, "1");
        return new ResponseEntity<>(new ErrorBody(code == null ? codeFor(status) : code,
                message == null ? messageFor(status) : message, details, traceId), headers, status);
    }

    private static String codeFor(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> "INVALID_ARGUMENT";
            case 401 -> "UNAUTHORIZED";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT_FOUND";
            case 409 -> "CONFLICT";
            case 413 -> "PAYLOAD_TOO_LARGE";
            case 429 -> "TOO_MANY_REQUESTS";
            case 503 -> "SERVICE_UNAVAILABLE";
            default -> status.is4xxClientError() ? "HTTP_" + status.value() : "INTERNAL_ERROR";
        };
    }

    private static String messageFor(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> "请求参数无效。";
            case 401 -> "请先登录。";
            case 403 -> "没有权限执行此操作。";
            case 404 -> "未找到请求的资源。";
            case 409 -> "请求与当前状态冲突。";
            case 413 -> "请求的数据超出大小限制。";
            case 429 -> "请求过于频繁，请稍后重试。";
            case 503 -> "服务暂不可用，请稍后重试。";
            default -> "请求失败。";
        };
    }
}
