package com.lingcanvas.controller;

import com.lingcanvas.captcha.model.common.ResponseModel;
import com.lingcanvas.captcha.model.vo.CaptchaVO;
import com.lingcanvas.common.ApiResponse;
import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.exception.LingCanvasFrameException;
import com.lingcanvas.service.CaptchaHandle;
import com.lingcanvas.service.EmailVerificationService;
import com.lingcanvas.service.UserService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

@Slf4j
@Profile("ai")
@RestController
public class EmailAuthController {
    private final UserService users;
    private final EmailVerificationService verification;
    private final CaptchaHandle captchaHandle;
    private final RestClient creationClient;
    private final long welcomeCredits;

    public EmailAuthController(
            UserService users,
            EmailVerificationService verification,
            CaptchaHandle captchaHandle,
            @Value("${AI_CREATION_URL:http://127.0.0.1:16104}") String creationUrl,
            @Value("${AI_INTERNAL_KEY:}") String internalKey,
            @Value("${AI_WELCOME_CREDITS:30}") long welcomeCredits) {
        this.users = users;
        this.verification = verification;
        this.captchaHandle = captchaHandle;
        this.welcomeCredits = Math.max(0, welcomeCredits);
        if (internalKey != null && !internalKey.isBlank()) {
            var rf = new SimpleClientHttpRequestFactory();
            rf.setConnectTimeout(Duration.ofSeconds(2));
            rf.setReadTimeout(Duration.ofSeconds(3));
            this.creationClient = RestClient.builder()
                    .baseUrl(creationUrl)
                    .requestFactory(rf)
                    .defaultHeader("X-AI-Internal", internalKey)
                    .build();
        } else {
            this.creationClient = null;
        }
    }

    public record SendCodeRequest(
            @NotBlank String code,
            @NotBlank @Pattern(regexp = "send_email_code") String operation,
            @NotBlank @Email @Size(max = 128) String email,
            @NotBlank @Size(max = 512) String captchaVerification) {}

    public record SendCodeResponse(boolean sent, long cooldownSeconds) {}

    public record EmailRegistration(
            @NotBlank String code,
            @NotBlank @Pattern(regexp = "register_email") String operation,
            @NotBlank @Email @Size(max = 128) String email,
            @NotBlank @Pattern(regexp = "[0-9]{6}") String verifyCode,
            @NotBlank @Size(min = 8, max = 128) String password) {}

    @PostMapping("/user/register/email/code")
    public ApiResponse<SendCodeResponse> sendEmailCode(@Valid @RequestBody SendCodeRequest input) {
        CaptchaVO captchaVO = new CaptchaVO();
        captchaVO.setCaptchaVerification(input.captchaVerification().trim());
        ResponseModel captchaRes = captchaHandle.verification(captchaVO);
        if (captchaRes == null || !captchaRes.isSuccess()) {
            String msg = (captchaRes != null && captchaRes.getRepMsg() != null && !captchaRes.getRepMsg().isBlank())
                    ? captchaRes.getRepMsg()
                    : "人机验证已失效，请重新完成滑块验证";
            throw new LingCanvasFrameException(BaseCode.VERIFY_CAPTCHA_EMPTY.getCode(), msg);
        }
        String normalized = verification.normalizeEmail(input.email());
        users.ensureEmailAvailable(normalized);
        long cooldown = verification.sendRegistrationCode(normalized);
        return ApiResponse.ok(new SendCodeResponse(true, cooldown));
    }

    @PostMapping("/user/register/email")
    public ApiResponse<Boolean> registerByEmail(@Valid @RequestBody EmailRegistration input) {
        String normalized = verification.normalizeEmail(input.email());
        users.ensureEmailAvailable(normalized);
        verification.verifyOrThrow(normalized, input.verifyCode());
        long userId = users.registerByEmail(normalized, input.password());
        grantWelcomeCreditsBestEffort(userId);
        return ApiResponse.ok(true);
    }

    private void grantWelcomeCreditsBestEffort(long userId) {
        if (creationClient == null || welcomeCredits <= 0) return;
        try {
            creationClient.post()
                    .uri("/internal/credits/welcome")
                    .body(Map.of("userId", Long.toString(userId), "credits", welcomeCredits))
                    .retrieve()
                    .toBodilessEntity();
            log.info("Granted {} welcome credits to new user {}", welcomeCredits, userId);
        } catch (Exception failure) {
            log.warn("Deferred welcome credits grant for user {} ({})", userId, failure.getClass().getSimpleName());
        }
    }
}
