package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.catalog.CatalogConfiguration;
import com.lingcanvas.ai.trade.TradeConfiguration;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@Import({TradeConfiguration.class, CatalogConfiguration.class})
public class CampaignApplication {
    public static void main(String[] args) {
        SpringApplication.run(CampaignApplication.class, args);
    }

    @Bean
    FilterRegistrationBean<Filter> purchaseNoStore() {
        Filter filter = (request,response,chain) -> {
            String method = ((HttpServletRequest) request).getMethod();
            if ("GET".equals(method) || "HEAD".equals(method)) {
                ((HttpServletResponse) response).setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
            }
            chain.doFilter(request,response);
        };
        var registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/api/purchases","/api/purchases/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }
}
