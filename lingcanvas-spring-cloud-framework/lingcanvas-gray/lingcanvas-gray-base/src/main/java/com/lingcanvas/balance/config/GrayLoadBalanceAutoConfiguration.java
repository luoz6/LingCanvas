package com.lingcanvas.balance.config;

import com.lingcanvas.context.ContextHandler;
import com.lingcanvas.enhance.config.EnhanceLoadBalancerClientConfiguration;
import com.lingcanvas.enhance.config.EnhanceLoadBalancerClientConfiguration.BlockingSupportConfiguration;
import com.lingcanvas.enhance.config.EnhanceLoadBalancerClientConfiguration.ReactiveSupportConfiguration;
import com.lingcanvas.filter.AbstractServerFilter;
import com.lingcanvas.filter.impl.ServerGrayFilter;
import com.lingcanvas.fiterbalance.DefaultFilterLoadBalance;
import org.springframework.cloud.loadbalancer.annotation.LoadBalancerClients;
import org.springframework.context.annotation.Bean;

import java.util.List;

/**
 * @description: 灰度版本选择相关配置
 * @author: 阿星不是程序员
 **/
@LoadBalancerClients(defaultConfiguration = {EnhanceLoadBalancerClientConfiguration.class, ReactiveSupportConfiguration.class, BlockingSupportConfiguration.class})
public class GrayLoadBalanceAutoConfiguration {

    @Bean
    public DefaultFilterLoadBalance defaultFilterLoadBalance(List<AbstractServerFilter> strategyEnabledFilterList){
        return new DefaultFilterLoadBalance(strategyEnabledFilterList);
    }

    @Bean
    public AbstractServerFilter serverGrayFilter(ContextHandler contextHandler) {
        return new ServerGrayFilter(contextHandler);
    }
}
