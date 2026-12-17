package com.lingcanvas.initialize.impl.composite;

import com.lingcanvas.initialize.impl.composite.init.CompositeInit;
import org.springframework.context.annotation.Bean;

/**
 * @description: 组合模式配置
 * @author: 阿星不是程序员
 **/
public class CompositeAutoConfiguration {

    @Bean
    public CompositeContainer compositeContainer(){
        return new CompositeContainer();
    }

    @Bean
    public CompositeInit compositeInit(CompositeContainer compositeContainer){
        return new CompositeInit(compositeContainer);
    }
}
