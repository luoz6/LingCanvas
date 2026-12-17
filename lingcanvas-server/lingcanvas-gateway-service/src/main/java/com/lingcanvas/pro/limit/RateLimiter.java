package com.lingcanvas.pro.limit;

import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.exception.LingCanvasFrameException;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * @description: 线上限流工具
 * @author: 阿星不是程序员
 **/
public class RateLimiter {

    private final Semaphore semaphore;
    private final TimeUnit timeUnit;

    public RateLimiter(int maxPermitsPerSecond) {
        this.timeUnit = TimeUnit.SECONDS;
        this.semaphore = new Semaphore(maxPermitsPerSecond);
    }

    public void acquire() throws InterruptedException {
        if (!semaphore.tryAcquire(1, timeUnit)) {
            throw new LingCanvasFrameException(BaseCode.OPERATION_IS_TOO_FREQUENT_PLEASE_TRY_AGAIN_LATER);
        }
    }

    public void release() {
        semaphore.release();
    }
}
