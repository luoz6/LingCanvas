package com.lingcanvas.exception;

import com.lingcanvas.common.ApiResponse;
import com.lingcanvas.conf.RequestTemporaryWrapper;
import com.lingcanvas.enums.BaseCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * @description: 自定义异常
 * @author: 阿星不是程序员
 **/
@Slf4j
public class GatewayDefaultExceptionHandler implements ErrorWebExceptionHandler {

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        //1.获取响应对象
        ServerHttpResponse response = exchange.getResponse();
        if (AiGatewayResponse.usesErrorBody(exchange)) {
            if (response.isCommitted()) {
                log.warn("AI response interrupted traceId={} type={}",
                        AiGatewayResponse.traceId(exchange), ex.getClass().getSimpleName());
                return Mono.error(ex);
            }
            return AiGatewayResponse.reject(exchange, aiStatus(ex));
        }
        //2.response是否结束  用于多个异常处理时候
        if (response.isCommitted()) {
            return Mono.error(ex);
        }
        //2.设置响应头类型
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        //3.设置响应状态吗
        HttpStatusCode status = HttpStatus.INTERNAL_SERVER_ERROR;
        RequestTemporaryWrapper requestTemporaryWrapper = new RequestTemporaryWrapper();
        if (ex instanceof ResponseStatusException responseStatusException) {
            status = responseStatusException.getStatusCode();
            if (status.value() == HttpStatus.NOT_FOUND.value()) {
                String path = exchange.getRequest().getPath().value();
                String methodValue = exchange.getRequest().getMethod().name();
                requestTemporaryWrapper.setApiResponse(ApiResponse.error(BaseCode.NOT_FOUND.getCode(),
                        String.format(BaseCode.NOT_FOUND.getMsg(),methodValue,path)));
            } else {
                requestTemporaryWrapper.setApiResponse(ApiResponse.error(-100,"请求失败"));
            }
        }else if (ex instanceof LingCanvasFrameException) {
            LingCanvasFrameException lingCanvasFrameException = (LingCanvasFrameException)ex;
            ApiResponse<String> apiResponse = ApiResponse.error(lingCanvasFrameException.getCode(), lingCanvasFrameException.getMessage());
            requestTemporaryWrapper.setApiResponse(apiResponse);
            status = HttpStatus.OK;
        }else if (ex instanceof ArgumentException) {
            ArgumentException ae = (ArgumentException)ex;
            ApiResponse<Object> apiResponse = ApiResponse.error(ae.getCode(), ae.getMessage());
            apiResponse.setData(ae.getArgumentErrorList());
            requestTemporaryWrapper.setApiResponse(apiResponse);
            status = HttpStatus.OK;
        }else if (ex instanceof Exception) {
            ApiResponse<String> apiResponse = ApiResponse.error(-100,"网络异常!");
            requestTemporaryWrapper.setApiResponse(apiResponse);
            status = HttpStatus.OK;
        }
        response.setStatusCode(status);
        //4.设置响应内容
        return response
                .writeWith(Mono.fromSupplier(() -> {
                    DataBufferFactory bufferFactory = response.bufferFactory();
                    ObjectMapper objectMapper = new ObjectMapper();
                    try {
                        //设置响应到response的数据
                        return bufferFactory.wrap(objectMapper.writeValueAsBytes(requestTemporaryWrapper.getApiResponse()));
                    } catch (JsonProcessingException e) {
                        log.error("response error",e);
                        return null;
                    }
                }));
    }

    private static HttpStatus aiStatus(Throwable error) {
        if (error instanceof ResponseStatusException response) {
            int status = response.getStatusCode().value();
            if (status >= 502 && status <= 504) return HttpStatus.SERVICE_UNAVAILABLE;
            var standard = HttpStatus.resolve(status);
            if (standard != null && standard.isError()) return standard;
        }
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(error);
        if (cause instanceof java.io.IOException || cause instanceof java.util.concurrent.TimeoutException
                || cause instanceof io.netty.handler.timeout.TimeoutException) {
            return HttpStatus.SERVICE_UNAVAILABLE;
        }
        return HttpStatus.INTERNAL_SERVER_ERROR;
    }
}
