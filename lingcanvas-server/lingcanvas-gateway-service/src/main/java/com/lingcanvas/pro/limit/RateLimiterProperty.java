package com.lingcanvas.pro.limit;

import lombok.Data;
import org.springframework.beans.factory.annotation.Value;

/**
 * @description: 线上限流工具属性
 * @author: 阿星不是程序员
 **/
@Data
public class RateLimiterProperty {

    @Value("${rate.switch:false}")
    private Boolean rateSwitch;

    @Value("${rate.permits:200}")
    private Integer ratePermits;
}
