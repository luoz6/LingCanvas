package com.lingcanvas.service.composite.register;


import com.lingcanvas.dto.UserRegisterDto;
import com.lingcanvas.enums.CompositeCheckType;
import com.lingcanvas.initialize.impl.composite.AbstractComposite;


/**
 * @description: 用户注册验证基类，用户注册的相关验证逻辑继承此类
 * @author: 阿星不是程序员
 **/
public abstract class AbstractUserRegisterCheckHandler extends AbstractComposite<UserRegisterDto> {

    @Override
    public String type() {
        return CompositeCheckType.USER_REGISTER_CHECK.getValue();
    }
}
