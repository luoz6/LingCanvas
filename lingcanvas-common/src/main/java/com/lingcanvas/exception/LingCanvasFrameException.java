package com.lingcanvas.exception;

import com.lingcanvas.common.ApiResponse;
import com.lingcanvas.enums.BaseCode;
import lombok.Data;

/**
 * @description: 业务异常
 * @author: 阿星不是程序员
 **/
@Data
public class LingCanvasFrameException extends BaseException {

	private Integer code;

	private String message;

	public LingCanvasFrameException() {
		super();
	}

	public LingCanvasFrameException(String message) {
		super(message);
	}


	public LingCanvasFrameException(String code, String message) {
		super(message);
		this.code = Integer.parseInt(code);
		this.message = message;
	}

	public LingCanvasFrameException(Integer code, String message) {
		super(message);
		this.code = code;
		this.message = message;
	}

	public LingCanvasFrameException(BaseCode baseCode) {
		super(baseCode.getMsg());
		this.code = baseCode.getCode();
		this.message = baseCode.getMsg();
	}

	public LingCanvasFrameException(ApiResponse apiResponse) {
		super(apiResponse.getMessage());
		this.code = apiResponse.getCode();
		this.message = apiResponse.getMessage();
	}

	public LingCanvasFrameException(Throwable cause) {
		super(cause);
	}

	public LingCanvasFrameException(String message, Throwable cause) {
		super(message, cause);
		this.message = message;
	}

	public LingCanvasFrameException(Integer code, String message, Throwable cause) {
		super(message, cause);
		this.code = code;
		this.message = message;
	}
}
