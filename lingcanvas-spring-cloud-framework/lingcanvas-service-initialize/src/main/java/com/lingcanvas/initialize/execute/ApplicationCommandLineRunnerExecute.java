package com.lingcanvas.initialize.execute;

import com.lingcanvas.initialize.execute.base.AbstractApplicationExecute;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.ConfigurableApplicationContext;

import static com.lingcanvas.initialize.constant.InitializeHandlerType.APPLICATION_COMMAND_LINE_RUNNER;

/**
 * @description: 用于处理 {@link CommandLineRunner} 应用程序启动事件。
 * @author: 阿星不是程序员
 **/
public class ApplicationCommandLineRunnerExecute extends AbstractApplicationExecute implements CommandLineRunner {

    public ApplicationCommandLineRunnerExecute(ConfigurableApplicationContext applicationContext){
        super(applicationContext);
    }

    @Override
    public void run(final String... args) {
        execute();
    }

    @Override
    public String type() {
        return APPLICATION_COMMAND_LINE_RUNNER;
    }
}
