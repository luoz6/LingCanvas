package com.lingcanvas.initialize.execute;

import com.lingcanvas.initialize.execute.base.AbstractApplicationExecute;
import org.springframework.context.ConfigurableApplicationContext;

import jakarta.annotation.PostConstruct;

import static com.lingcanvas.initialize.constant.InitializeHandlerType.APPLICATION_POST_CONSTRUCT;

/**
 * @description: 用于处理 {@link PostConstruct} 应用程序启动事件。
 * @author: 阿星不是程序员
 **/
public class ApplicationPostConstructExecute extends AbstractApplicationExecute {

    public ApplicationPostConstructExecute(ConfigurableApplicationContext applicationContext){
        super(applicationContext);
    }

    @PostConstruct
    public void postConstructExecute() {
        execute();
    }

    @Override
    public String type() {
        return APPLICATION_POST_CONSTRUCT;
    }
}
