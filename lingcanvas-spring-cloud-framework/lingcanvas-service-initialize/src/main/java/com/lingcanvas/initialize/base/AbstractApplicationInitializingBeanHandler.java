package com.lingcanvas.initialize.base;

import org.springframework.beans.factory.InitializingBean;

import static com.lingcanvas.initialize.constant.InitializeHandlerType.APPLICATION_INITIALIZING_BEAN;

/**
 * @description: 用于处理 {@link InitializingBean} 类型 初始化执行 抽象
 * @author: 阿星不是程序员
 **/
public abstract class AbstractApplicationInitializingBeanHandler implements InitializeHandler {

    @Override
    public String type() {
        return APPLICATION_INITIALIZING_BEAN;
    }
}
