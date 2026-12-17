package com.lingcanvas.service;

import com.alibaba.fastjson.JSONObject;
import com.lingcanvas.core.RedisKeyManage;
import com.lingcanvas.util.StringUtil;
import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.exception.LingCanvasFrameException;
import com.lingcanvas.jwt.TokenUtil;
import com.lingcanvas.redis.RedisCache;
import com.lingcanvas.redis.RedisKeyBuild;
import com.lingcanvas.vo.UserVo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * @description: token service
 * @author: 阿星不是程序员
 **/

@Component
public class TokenService {

    private static final String TOKEN_SECRET = "CSYZWECHAT";

    @Autowired
    private RedisCache redisCache;

    public String parseToken(String token){
        String userStr = TokenUtil.parseToken(token,TOKEN_SECRET);
        if (StringUtil.isNotEmpty(userStr)) {
            return JSONObject.parseObject(userStr).getString("userId");
        }
        return null;
    }

    public UserVo getUser(String token){
        UserVo userVo = null;
        String userId = parseToken(token);
        if (StringUtil.isNotEmpty(userId)) {
            userVo = redisCache.get(RedisKeyBuild.createRedisKey(RedisKeyManage.USER_LOGIN, userId), UserVo.class);
        }
        return Optional.ofNullable(userVo).orElseThrow(() -> new LingCanvasFrameException(BaseCode.USER_EMPTY));
    }
}
