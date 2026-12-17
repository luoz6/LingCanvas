package com.lingcanvas.conf;

import com.lingcanvas.common.ApiResponse;
import lombok.Data;

import java.util.Map;

/**
 * @description: 临时信息
 * @author: 阿星不是程序员
 **/
@Data
public class RequestTemporaryWrapper {

    private Map<String,String> map;

    private ApiResponse<?> apiResponse;
}
