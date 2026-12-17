package com.lingcanvas.service.init;

import cn.hutool.core.collection.CollectionUtil;
import com.lingcanvas.BusinessThreadPool;
import com.lingcanvas.handler.BloomFilterHandler;
import com.lingcanvas.initialize.base.AbstractApplicationPostConstructHandler;
import com.lingcanvas.service.UserService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * @description: 初始化用户注册布隆过滤器
 * @author: 阿星不是程序员
 **/
@Component
public class UserBloomFilterInitData extends AbstractApplicationPostConstructHandler {

    @Autowired
    private BloomFilterHandler bloomFilterHandler;

    @Autowired
    private UserService userService;


    @Override
    public Integer executeOrder() {
        return 1;
    }

    @Override
    public void executeInit(final ConfigurableApplicationContext context) {
        BusinessThreadPool.execute(() -> {
            List<String> allMobile = userService.getAllMobile();
            if (CollectionUtil.isNotEmpty(allMobile)) {
                allMobile.forEach(mobile -> bloomFilterHandler.add(mobile));
            }
        });
    }
}
