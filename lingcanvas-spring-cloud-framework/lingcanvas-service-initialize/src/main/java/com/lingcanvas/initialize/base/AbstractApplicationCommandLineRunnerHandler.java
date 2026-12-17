package com.lingcanvas.initialize.base;

import org.springframework.boot.CommandLineRunner;

import static com.lingcanvas.initialize.constant.InitializeHandlerType.APPLICATION_COMMAND_LINE_RUNNER;
import static com.lingcanvas.initialize.constant.InitializeHandlerType.APPLICATION_POST_CONSTRUCT;

/**
 * @description: 用于处理 {@link CommandLineRunner} 类型 初始化执行 抽象
 * @author: 阿星不是程序员
 **/
public abstract class AbstractApplicationCommandLineRunnerHandler implements InitializeHandler {

    @Override
    public String type() {
        return APPLICATION_COMMAND_LINE_RUNNER;
    }
}
