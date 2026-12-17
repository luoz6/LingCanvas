package com.lingcanvas.service;

import com.lingcanvas.client.BaseDataClient;
import com.lingcanvas.common.ApiResponse;
import com.lingcanvas.core.RedisKeyManage;
import com.lingcanvas.dto.GetChannelDataByCodeDto;
import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.exception.ArgumentError;
import com.lingcanvas.exception.ArgumentException;
import com.lingcanvas.exception.LingCanvasFrameException;
import com.lingcanvas.redis.RedisCache;
import com.lingcanvas.redis.RedisKeyBuild;
import com.lingcanvas.util.StringUtil;
import com.lingcanvas.vo.GetChannelDataVo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.lingcanvas.constant.GatewayConstant.CODE;

/**
 * @description: 渠道数据获取
 * @author: 阿星不是程序员
 **/
@Slf4j
@Service
public class ChannelDataService {

    private final static String EXCEPTION_MESSAGE = "code参数为空";

    @Lazy
    @Autowired
    private BaseDataClient baseDataClient;

    @Autowired
    private RedisCache redisCache;

    @Autowired
    private ThreadPoolExecutor threadPoolExecutor;

    public void checkCode(String code){
        if (StringUtil.isEmpty(code)) {
            ArgumentError argumentError = new ArgumentError();
            argumentError.setArgumentName(CODE);
            argumentError.setMessage(EXCEPTION_MESSAGE);
            List<ArgumentError> argumentErrorList = new ArrayList<>();
            argumentErrorList.add(argumentError);
            throw new ArgumentException(BaseCode.ARGUMENT_EMPTY.getCode(),argumentErrorList);
        }
    }

    public GetChannelDataVo getChannelDataByCode(String code){
        checkCode(code);
        GetChannelDataVo channelDataVo = getChannelDataByRedis(code);
        if (Objects.isNull(channelDataVo)) {
            channelDataVo = getChannelDataByClient(code);
            setChannelDataRedis(code,channelDataVo);
        }
        return channelDataVo;
    }

    private GetChannelDataVo getChannelDataByRedis(String code){
        return redisCache.get(RedisKeyBuild.createRedisKey(RedisKeyManage.CHANNEL_DATA,code),GetChannelDataVo.class);
    }

    private void setChannelDataRedis(String code,GetChannelDataVo getChannelDataVo){
        redisCache.set(RedisKeyBuild.createRedisKey(RedisKeyManage.CHANNEL_DATA,code),getChannelDataVo);
    }

    private GetChannelDataVo getChannelDataByClient(String code){
        GetChannelDataByCodeDto getChannelDataByCodeDto = new GetChannelDataByCodeDto();
        getChannelDataByCodeDto.setCode(code);

        Future<ApiResponse<GetChannelDataVo>> future =
                threadPoolExecutor.submit(() -> baseDataClient.getByCode(getChannelDataByCodeDto));
        try {
            return readChannel(future.get(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("baseDataClient getByCode Interrupted",e);
            throw new LingCanvasFrameException(BaseCode.THREAD_INTERRUPTED);
        } catch (ExecutionException e) {
            log.error("baseDataClient getByCode execution exception",e);
            throw new LingCanvasFrameException(BaseCode.SYSTEM_ERROR);
        } catch (TimeoutException e) {
            log.error("baseDataClient getByCode timeout exception",e);
            throw new LingCanvasFrameException(BaseCode.EXECUTE_TIME_OUT);
        }
    }

    static GetChannelDataVo readChannel(ApiResponse<GetChannelDataVo> response) {
        // Feign fallback returns an error envelope, not an ExecutionException.
        if (response == null || Objects.equals(response.getCode(), BaseCode.SYSTEM_ERROR.getCode())
                || Objects.equals(response.getCode(), BaseCode.EXECUTE_TIME_OUT.getCode())) {
            throw new LingCanvasFrameException(BaseCode.SYSTEM_ERROR);
        }
        if (!Objects.equals(response.getCode(), BaseCode.SUCCESS.getCode()) || response.getData() == null
                || StringUtil.isEmpty(response.getData().getCode())) {
            throw new LingCanvasFrameException(BaseCode.CHANNEL_DATA_NOT_EXIST);
        }
        return response.getData();
    }
}
