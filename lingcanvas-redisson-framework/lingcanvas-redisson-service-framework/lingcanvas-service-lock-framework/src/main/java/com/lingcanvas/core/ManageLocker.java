package com.lingcanvas.core;

import com.lingcanvas.servicelock.LockType;
import com.lingcanvas.servicelock.ServiceLocker;
import com.lingcanvas.servicelock.impl.RedissonFairLocker;
import com.lingcanvas.servicelock.impl.RedissonReadLocker;
import com.lingcanvas.servicelock.impl.RedissonReentrantLocker;
import com.lingcanvas.servicelock.impl.RedissonWriteLocker;
import org.redisson.api.RedissonClient;

import java.util.HashMap;
import java.util.Map;

import static com.lingcanvas.servicelock.LockType.Fair;
import static com.lingcanvas.servicelock.LockType.Read;
import static com.lingcanvas.servicelock.LockType.Reentrant;
import static com.lingcanvas.servicelock.LockType.Write;

/**
 * @description: 分布式锁 锁缓存
 * @author: 阿星不是程序员
 **/
public class ManageLocker {

    private final Map<LockType, ServiceLocker> cacheLocker = new HashMap<>();

    public ManageLocker(RedissonClient redissonClient){
        cacheLocker.put(Reentrant,new RedissonReentrantLocker(redissonClient));
        cacheLocker.put(Fair,new RedissonFairLocker(redissonClient));
        cacheLocker.put(Write,new RedissonWriteLocker(redissonClient));
        cacheLocker.put(Read,new RedissonReadLocker(redissonClient));
    }

    public ServiceLocker getReentrantLocker(){
        return cacheLocker.get(Reentrant);
    }

    public ServiceLocker getFairLocker(){
        return cacheLocker.get(Fair);
    }

    public ServiceLocker getWriteLocker(){
        return cacheLocker.get(Write);
    }

    public ServiceLocker getReadLocker(){
        return cacheLocker.get(Read);
    }
}
