package com.lingcanvas.ai.campaign;

import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@Order(0)
@RestControllerAdvice(assignableTypes = PurchaseHistoryController.class)
class PurchaseHistoryErrors {
    private static final Logger LOG = LoggerFactory.getLogger(PurchaseHistoryErrors.class);
    record Body(String code, String message, String traceId) {}

    @ExceptionHandler(Exception.class)
    ResponseEntity<Body> respond(Exception error, HttpServletRequest request) {
        String traceId = trace(request.getHeader("X-Trace-Id"));
        if (error instanceof ResponseStatusException status) {
            if ("INVALID_CURSOR".equals(status.getReason())) {
                return body(400, "INVALID_CURSOR", "分页位置无效，请从第一页重新查询。", traceId);
            }
            if (status.getStatusCode().value() == 401) {
                return body(401, "UNAUTHORIZED", "请先登录。", traceId);
            }
            if (status.getStatusCode().value() == 400) return invalid(traceId);
            if (status.getStatusCode().value() == 429) {
                return body(429, "CAMPAIGN_BUSY", "查询较多，请稍后重试。", traceId);
            }
        }
        if (error instanceof MethodArgumentTypeMismatchException) return invalid(traceId);
        LOG.error("Purchase history failed traceId={} type={}", traceId, error.getClass().getSimpleName());
        if (error instanceof DataAccessResourceFailureException || error instanceof QueryTimeoutException) {
            return body(503, "SERVICE_UNAVAILABLE", "购买记录暂时不可用，请稍后重试。", traceId);
        }
        return body(500, "INTERNAL_ERROR", "暂时无法读取购买记录。", traceId);
    }

    static String trace(String supplied) {
        return supplied != null && supplied.matches("[0-9a-f-]{36}") ? supplied : UUID.randomUUID().toString();
    }

    private static ResponseEntity<Body> invalid(String traceId) {
        return body(400, "INVALID_ARGUMENT", "查询参数无效。", traceId);
    }

    private static ResponseEntity<Body> body(int status, String code, String message, String traceId) {
        var response = ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header("X-Trace-Id", traceId);
        if (status == 429) response.header(HttpHeaders.RETRY_AFTER,"1");
        return response.body(new Body(code, message, traceId));
    }
}
