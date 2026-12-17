package com.lingcanvas.property;

import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * @description: 配置属性
 * @author: 阿星不是程序员
 **/
@Data
@Component
public class GatewayProperty {
    /**
     * 需要做频率限制的路径
     */
    @Value("${api.limit.paths:#{null}}")
    private String[] apiRestrictPaths;

    @Value("${skip.check.token.paths:/**/user/authentication,/**/user/update/**}")
    private String[] checkTokenPaths;

    @Value("${skip.check.parmeter.paths:}")
    private String[] checkSkipParmeterPaths;

    @Value("${allow.normal.access:true}")
    private boolean allowNormalAccess;

    @Value("${userId.paths:}")
    private String[] userIdPaths;
}
