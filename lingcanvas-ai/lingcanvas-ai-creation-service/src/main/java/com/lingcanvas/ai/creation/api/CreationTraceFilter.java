package com.lingcanvas.ai.creation.api;

import com.lingcanvas.ai.trade.Trade;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CreationTraceFilter extends OncePerRequestFilter {
    static final String HEADER = "X-Trace-Id";
    static final String ATTRIBUTE = CreationTraceFilter.class.getName() + ".traceId";
    private static final Pattern TRACE = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Logger LOG = LoggerFactory.getLogger(CreationTraceFilter.class);
    private final byte[] internalKey;

    CreationTraceFilter(@Value("${AI_INTERNAL_KEY}") String internalKey) {
        this.internalKey = internalKey.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.startsWith("/api/") && !path.startsWith("/internal/");
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = (String) request.getAttribute(ATTRIBUTE);
        if (traceId == null) {
            traceId = newTrace(request);
            request.setAttribute(ATTRIBUTE, traceId);
        }
        if (!response.isCommitted()) response.setHeader(HEADER, traceId);
        try (var ignored = MDC.putCloseable("traceId", traceId)) {
            chain.doFilter(request, response);
            if (!isAsyncStarted(request)) LOG.info("Creation request method={} status={}", request.getMethod(), response.getStatus());
        }
    }

    private String newTrace(HttpServletRequest request) {
        String traceId = request.getHeader(HEADER);
        String supplied = request.getHeader(Trade.INTERNAL);
        if (traceId != null && TRACE.matcher(traceId).matches() && supplied != null
                && MessageDigest.isEqual(internalKey, supplied.getBytes(StandardCharsets.UTF_8))) return traceId;
        return UUID.randomUUID().toString();
    }
}
