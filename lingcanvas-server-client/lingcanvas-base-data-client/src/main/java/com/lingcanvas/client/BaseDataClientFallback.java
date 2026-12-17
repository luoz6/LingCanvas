package com.lingcanvas.client;

import com.lingcanvas.common.ApiResponse;
import com.lingcanvas.dto.AreaGetDto;
import com.lingcanvas.dto.AreaSelectDto;
import com.lingcanvas.dto.GetChannelDataByCodeDto;
import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.vo.AreaVo;
import com.lingcanvas.vo.GetChannelDataVo;
import com.lingcanvas.vo.TokenDataVo;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * @description: 用户服务 feign 异常
 * @author: 阿星不是程序员
 **/
@Component
public class BaseDataClientFallback implements BaseDataClient{
    @Override
    public ApiResponse<GetChannelDataVo> getByCode(final GetChannelDataByCodeDto dto) {
        return ApiResponse.error(BaseCode.SYSTEM_ERROR);
    }

    @Override
    public ApiResponse<TokenDataVo> get() {
        return ApiResponse.error(BaseCode.SYSTEM_ERROR);
    }

    @Override
    public ApiResponse<List<AreaVo>> selectByIdList(final AreaSelectDto dto) {
        return ApiResponse.error(BaseCode.SYSTEM_ERROR);
    }

    @Override
    public ApiResponse<AreaVo> getById(final AreaGetDto dto) {
        return ApiResponse.error(BaseCode.SYSTEM_ERROR);
    }
}
