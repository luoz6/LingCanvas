package com.lingcanvas.context.config;

import com.lingcanvas.context.ContextHandler;
import com.lingcanvas.context.filter.GatewayWorkClearFilter;
import com.lingcanvas.context.filter.GatewayWorkRouteFilter;
import com.lingcanvas.context.impl.GatewayContextHandler;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.context.annotation.Bean;

/**
 * @description: Gateway配置
 * @author: 阿星不是程序员
 **/
public class GatewayContextAutoConfiguration {

    @Bean
    public GlobalFilter gatewayWorkRouteFilter() {
        return new GatewayWorkRouteFilter();
    }

    @Bean
    public GlobalFilter gatewayWorkClearFilter() {
        return new GatewayWorkClearFilter();
    }

    @Bean
    public ContextHandler webMvcContext(){
        return new GatewayContextHandler();
    }
}
