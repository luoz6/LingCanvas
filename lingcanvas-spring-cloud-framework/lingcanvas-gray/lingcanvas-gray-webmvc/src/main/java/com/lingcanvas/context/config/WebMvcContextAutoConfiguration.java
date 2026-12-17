package com.lingcanvas.context.config;

import com.lingcanvas.context.ContextHandler;
import com.lingcanvas.context.impl.WebMvcContextHandler;
import org.springframework.context.annotation.Bean;

/**
 * @description: WebMvc配置
 * @author: 阿星不是程序员
 **/
public class WebMvcContextAutoConfiguration {

    @Bean
    public ContextHandler webMvcContext(){
        return new WebMvcContextHandler();
    }
}
