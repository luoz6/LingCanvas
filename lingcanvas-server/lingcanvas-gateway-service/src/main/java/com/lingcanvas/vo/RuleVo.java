package com.lingcanvas.vo;

import lombok.Data;

/**
 * @description: 普通对象 返回vo
 * @author: 阿星不是程序员
 **/
@Data
public class RuleVo {

    private String id;

    private Integer statTime;

    private Integer statTimeType;

    private Integer threshold;

    private Integer effectiveTime;

    private Integer effectiveTimeType;

    private String limitApi;

    private String message;

    private Integer status;
}
