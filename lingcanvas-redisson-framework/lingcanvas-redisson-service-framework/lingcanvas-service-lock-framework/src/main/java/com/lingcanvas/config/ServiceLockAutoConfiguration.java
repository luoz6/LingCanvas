package com.lingcanvas.config;

import com.lingcanvas.constant.LockInfoType;
import com.lingcanvas.core.ManageLocker;
import com.lingcanvas.lockinfo.LockInfoHandle;
import com.lingcanvas.lockinfo.factory.LockInfoHandleFactory;
import com.lingcanvas.lockinfo.impl.ServiceLockInfoHandle;
import com.lingcanvas.servicelock.aspect.ServiceLockAspect;
import com.lingcanvas.servicelock.factory.ServiceLockFactory;
import com.lingcanvas.util.ServiceLockTool;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Bean;

/**
 * @description: 分布式锁 配置
 * @author: 阿星不是程序员
 **/
public class ServiceLockAutoConfiguration {

    @Bean(LockInfoType.SERVICE_LOCK)
    public LockInfoHandle serviceLockInfoHandle(){
        return new ServiceLockInfoHandle();
    }

    @Bean
    public ManageLocker manageLocker(RedissonClient redissonClient){
        return new ManageLocker(redissonClient);
    }

    @Bean
    public ServiceLockFactory serviceLockFactory(ManageLocker manageLocker){
        return new ServiceLockFactory(manageLocker);
    }

    @Bean
    public ServiceLockAspect serviceLockAspect(LockInfoHandleFactory lockInfoHandleFactory,ServiceLockFactory serviceLockFactory){
        return new ServiceLockAspect(lockInfoHandleFactory,serviceLockFactory);
    }

    @Bean
    public ServiceLockTool serviceLockUtil(LockInfoHandleFactory lockInfoHandleFactory,ServiceLockFactory serviceLockFactory){
        return new ServiceLockTool(lockInfoHandleFactory,serviceLockFactory);
    }
}
