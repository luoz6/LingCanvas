package com.lingcanvas.dto;


import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * @description: 分页dto
 * @author: 阿星不是程序员
 **/
@Data
public class BasePageDto {


    @NotNull
    private Integer pageNumber;


    @NotNull
    private Integer pageSize;
}
