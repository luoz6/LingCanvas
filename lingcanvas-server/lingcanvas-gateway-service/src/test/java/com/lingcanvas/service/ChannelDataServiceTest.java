package com.lingcanvas.service;

import com.lingcanvas.common.ApiResponse;
import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.exception.LingCanvasFrameException;
import com.lingcanvas.vo.GetChannelDataVo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChannelDataServiceTest {
    @Test
    void fallbackIsNotAnUnknownChannel() {
        var unavailable = assertThrows(LingCanvasFrameException.class,
                () -> ChannelDataService.readChannel(ApiResponse.error(BaseCode.SYSTEM_ERROR)));
        assertEquals(BaseCode.SYSTEM_ERROR.getCode(), unavailable.getCode());
        var empty = ApiResponse.ok(new GetChannelDataVo());
        var missing = assertThrows(LingCanvasFrameException.class, () -> ChannelDataService.readChannel(empty));
        assertEquals(BaseCode.CHANNEL_DATA_NOT_EXIST.getCode(), missing.getCode());
    }
}
