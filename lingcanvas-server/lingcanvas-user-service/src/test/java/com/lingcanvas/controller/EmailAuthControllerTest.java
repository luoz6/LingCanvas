package com.lingcanvas.controller;

import com.lingcanvas.captcha.model.common.RepCodeEnum;
import com.lingcanvas.captcha.model.common.ResponseModel;
import com.lingcanvas.captcha.model.vo.CaptchaVO;
import com.lingcanvas.common.ApiResponse;
import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.exception.LingCanvasFrameException;
import com.lingcanvas.service.CaptchaHandle;
import com.lingcanvas.service.EmailVerificationService;
import com.lingcanvas.service.UserService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmailAuthControllerTest {

    @Test
    void rejectsInvalidOrReplayedCaptchaBeforeTouchingEmailOrUserStore() {
        UserService users = mock(UserService.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);
        CaptchaHandle captchaHandle = mock(CaptchaHandle.class);
        when(captchaHandle.verification(any(CaptchaVO.class)))
                .thenReturn(ResponseModel.errorMsg(RepCodeEnum.API_CAPTCHA_INVALID));

        EmailAuthController controller = new EmailAuthController(
                users, verification, captchaHandle, "http://127.0.0.1:16104", "", 30);

        var req = new EmailAuthController.SendCodeRequest(
                "WEB", "send_email_code", "user@example.com", "invalid-or-replayed-token");

        LingCanvasFrameException ex = assertThrows(
                LingCanvasFrameException.class, () -> controller.sendEmailCode(req));

        assertEquals(BaseCode.VERIFY_CAPTCHA_EMPTY.getCode(), ex.getCode());
        verify(users, never()).ensureEmailAvailable(any());
        verify(verification, never()).sendRegistrationCode(any());
    }

    @Test
    void dispatchesEmailCodeOnlyAfterSecondaryCaptchaVerificationSucceeds() {
        UserService users = mock(UserService.class);
        EmailVerificationService verification = mock(EmailVerificationService.class);
        CaptchaHandle captchaHandle = mock(CaptchaHandle.class);
        when(captchaHandle.verification(any(CaptchaVO.class))).thenReturn(ResponseModel.success());
        when(verification.normalizeEmail("Test@Example.com")).thenReturn("test@example.com");
        when(verification.sendRegistrationCode("test@example.com")).thenReturn(60L);

        EmailAuthController controller = new EmailAuthController(
                users, verification, captchaHandle, "http://127.0.0.1:16104", "", 30);

        var req = new EmailAuthController.SendCodeRequest(
                "WEB", "send_email_code", "Test@Example.com", "  valid-token-abc  ");

        ApiResponse<EmailAuthController.SendCodeResponse> res = controller.sendEmailCode(req);

        assertEquals(BaseCode.SUCCESS.getCode(), res.getCode());
        assertTrue(res.getData().sent());
        assertEquals(60L, res.getData().cooldownSeconds());

        ArgumentCaptor<CaptchaVO> captor = ArgumentCaptor.forClass(CaptchaVO.class);
        verify(captchaHandle).verification(captor.capture());
        assertEquals("valid-token-abc", captor.getValue().getCaptchaVerification());
        verify(users).ensureEmailAvailable("test@example.com");
        verify(verification).sendRegistrationCode("test@example.com");
    }
}
