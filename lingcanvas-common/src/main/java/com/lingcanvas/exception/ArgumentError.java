package com.lingcanvas.exception;

import lombok.Data;

/**
 * @description: 参数错误
 * @author: 阿星不是程序员
 **/
@Data
public class ArgumentError {

	private String argumentName;

	private String message;
}
