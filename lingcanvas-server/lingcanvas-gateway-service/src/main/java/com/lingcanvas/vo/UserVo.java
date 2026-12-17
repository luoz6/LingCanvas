package com.lingcanvas.vo;

import lombok.Data;

import java.util.Date;

/**
 * @description: 用户 返回vo
 * @author: 阿星不是程序员
 **/
@Data
public class UserVo {

    private String id;

    private String name;

    private String password;

    private Integer age;

    private Integer status;

    private Date createTime;

    private String mobile;

    private Date editTime;
}
