package com.lingcanvas.config;

import com.lingcanvas.constant.LockInfoType;
import com.lingcanvas.handle.RedissonDataHandle;
import com.lingcanvas.locallock.LocalLockCache;
import com.lingcanvas.lockinfo.LockInfoHandle;
import com.lingcanvas.lockinfo.factory.LockInfoHandleFactory;
import com.lingcanvas.lockinfo.impl.RepeatExecuteLimitLockInfoHandle;
import com.lingcanvas.repeatexecutelimit.aspect.RepeatExecuteLimitAspect;
import com.lingcanvas.servicelock.factory.ServiceLockFactory;
import org.springframework.context.annotation.Bean;

/**
 * @description: 防重复幂等配置
 * @author: 阿星不是程序员
 **/
public class RepeatExecuteLimitAutoConfiguration {

    @Bean(LockInfoType.REPEAT_EXECUTE_LIMIT)
    public LockInfoHandle repeatExecuteLimitHandle(){
        return new RepeatExecuteLimitLockInfoHandle();
    }

    @Bean
    public RepeatExecuteLimitAspect repeatExecuteLimitAspect(LocalLockCache localLockCache,
                                                             LockInfoHandleFactory lockInfoHandleFactory,
                                                             ServiceLockFactory serviceLockFactory,
                                                             RedissonDataHandle redissonDataHandle){
        return new RepeatExecuteLimitAspect(localLockCache, lockInfoHandleFactory,serviceLockFactory,redissonDataHandle);
    }
}
