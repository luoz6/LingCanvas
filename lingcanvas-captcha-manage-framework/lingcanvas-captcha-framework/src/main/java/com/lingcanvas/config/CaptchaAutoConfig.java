package com.lingcanvas.config;

import com.lingcanvas.properties.AjCaptchaProperties;
import com.lingcanvas.captcha.service.CaptchaCacheService;
import com.lingcanvas.captcha.service.CaptchaService;
import com.lingcanvas.captcha.service.impl.CaptchaServiceFactory;
import com.lingcanvas.service.CaptchaCacheServiceRedisImpl;
import com.lingcanvas.service.CaptchaHandle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * @description: 验证码配置
 * @author: 阿星不是程序员
 **/
public class CaptchaAutoConfig {

    @Bean
    public CaptchaHandle captchaHandle(CaptchaService captchaService){
        return new CaptchaHandle(captchaService);
    }

    @Bean(name = "AjCaptchaCacheService")
    @Primary
    public CaptchaCacheService captchaCacheService(AjCaptchaProperties config, StringRedisTemplate redisTemplate){
        //缓存类型redis/local/....
        CaptchaCacheService ret = CaptchaServiceFactory.getCache(config.getCacheType().name());
        if(ret instanceof CaptchaCacheServiceRedisImpl){
            ((CaptchaCacheServiceRedisImpl)ret).setStringRedisTemplate(redisTemplate);
        }
        return ret;
    }
}
