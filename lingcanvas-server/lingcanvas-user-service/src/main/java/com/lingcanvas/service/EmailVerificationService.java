package com.lingcanvas.service;

import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.exception.LingCanvasFrameException;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

@Slf4j
@Profile("ai")
@Service
public class EmailVerificationService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long OTP_TTL_SECONDS = 300;
    private static final long COOLDOWN_SECONDS = 60;
    private static final int MAX_VERIFY_ATTEMPTS = 5;

    private static final DefaultRedisScript<String> VERIFY_OTP_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local supplied = ARGV[1]
            local maxAttempts = tonumber(ARGV[2])
            if redis.call('EXISTS', key) == 0 then
                return 'EXPIRED'
            end
            local stored = redis.call('HGET', key, 'hash')
            local attempts = tonumber(redis.call('HGET', key, 'attempts') or '0')
            if attempts >= maxAttempts then
                redis.call('DEL', key)
                return 'TOO_MANY_ATTEMPTS'
            end
            if stored == supplied then
                redis.call('DEL', key)
                return 'OK'
            end
            attempts = redis.call('HINCRBY', key, 'attempts', 1)
            if attempts >= maxAttempts then
                redis.call('DEL', key)
                return 'TOO_MANY_ATTEMPTS'
            end
            return 'INVALID'
            """, String.class);

    private final StringRedisTemplate redis;
    private final JavaMailSenderImpl mailSender;
    private final String fromAddress;
    private final int dailyLimit;

    public EmailVerificationService(
            StringRedisTemplate redis,
            @Value("${AI_MAIL_HOST:mailpit}") String host,
            @Value("${AI_MAIL_PORT:1025}") int port,
            @Value("${AI_MAIL_USERNAME:}") String username,
            @Value("${AI_MAIL_PASSWORD:}") String password,
            @Value("${AI_MAIL_FROM:no-reply@lingcanvas.local}") String fromAddress,
            @Value("${AI_MAIL_SSL:false}") boolean ssl,
            @Value("${AI_MAIL_STARTTLS:false}") boolean startTls,
            @Value("${AI_MAIL_DAILY_LIMIT:20}") int dailyLimit) {
        this.redis = redis;
        this.fromAddress = fromAddress.isBlank() ? (username.isBlank() ? "no-reply@lingcanvas.local" : username) : fromAddress;
        this.dailyLimit = Math.max(1, dailyLimit);
        this.mailSender = buildMailSender(host, port, username, password, ssl, startTls);
    }

    private static JavaMailSenderImpl buildMailSender(String host, int port, String username, String password,
                                                      boolean ssl, boolean startTls) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(host);
        sender.setPort(port);
        sender.setDefaultEncoding("UTF-8");
        Properties props = sender.getJavaMailProperties();
        props.put("mail.transport.protocol", "smtp");
        props.put("mail.smtp.connectiontimeout", "8000");
        props.put("mail.smtp.timeout", "8000");
        props.put("mail.smtp.writetimeout", "8000");
        boolean hasAuth = username != null && !username.isBlank();
        if (hasAuth) {
            sender.setUsername(username);
            sender.setPassword(password);
            props.put("mail.smtp.auth", "true");
        } else {
            props.put("mail.smtp.auth", "false");
        }
        if (ssl) {
            props.put("mail.smtp.ssl.enable", "true");
            props.put("mail.smtp.socketFactory.port", String.valueOf(port));
            props.put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
        }
        if (startTls) {
            props.put("mail.smtp.starttls.enable", "true");
            props.put("mail.smtp.starttls.required", "true");
        }
        return sender;
    }

    public String normalizeEmail(String raw) {
        if (raw == null) return "";
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    public long sendRegistrationCode(String rawEmail) {
        String email = normalizeEmail(rawEmail);
        String emailHash = sha256Hex(email);
        String cooldownKey = "lc:auth:email:cd:" + emailHash;
        String dailyKey = "lc:auth:email:day:" + LocalDate.now(ZoneOffset.UTC) + ":" + emailHash;
        String otpKey = "lc:auth:email:otp:" + emailHash;

        Boolean acquiredCooldown = redis.opsForValue().setIfAbsent(cooldownKey, "1", Duration.ofSeconds(COOLDOWN_SECONDS));
        if (!Boolean.TRUE.equals(acquiredCooldown)) {
            throw new LingCanvasFrameException(BaseCode.OPERATION_IS_TOO_FREQUENT_PLEASE_TRY_AGAIN_LATER);
        }

        Long sentToday = redis.opsForValue().increment(dailyKey);
        if (sentToday != null && sentToday == 1L) {
            redis.expire(dailyKey, Duration.ofHours(25));
        }
        if (sentToday != null && sentToday > dailyLimit) {
            redis.delete(cooldownKey);
            throw new LingCanvasFrameException(BaseCode.USER_REGISTER_FREQUENCY);
        }

        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        String codeHash = sha256Hex(email + ":" + code);
        redis.opsForHash().put(otpKey, "hash", codeHash);
        redis.opsForHash().put(otpKey, "attempts", "0");
        redis.expire(otpKey, Duration.ofSeconds(OTP_TTL_SECONDS));

        try {
            sendHtmlEmail(email, code);
            log.info("Email verification code dispatched to {} via {}:{}", maskEmail(email), mailSender.getHost(), mailSender.getPort());
            return COOLDOWN_SECONDS;
        } catch (Exception failure) {
            redis.delete(cooldownKey);
            redis.delete(otpKey);
            log.error("Failed to send verification email to {} via {}:{}", maskEmail(email), mailSender.getHost(), mailSender.getPort(), failure);
            throw new LingCanvasFrameException(BaseCode.SYSTEM_ERROR.getCode(), "验证码邮件发送失败，请检查邮箱地址或稍后重试");
        }
    }

    public void verifyOrThrow(String rawEmail, String rawCode) {
        String email = normalizeEmail(rawEmail);
        String code = rawCode == null ? "" : rawCode.trim();
        if (!code.matches("[0-9]{6}")) {
            throw new LingCanvasFrameException(BaseCode.PARAMETER_ERROR.getCode(), "请输入 6 位数字验证码");
        }
        String otpKey = "lc:auth:email:otp:" + sha256Hex(email);
        String codeHash = sha256Hex(email + ":" + code);
        String result = redis.execute(VERIFY_OTP_SCRIPT, List.of(otpKey), codeHash, String.valueOf(MAX_VERIFY_ATTEMPTS));
        if ("OK".equals(result)) {
            return;
        }
        if ("TOO_MANY_ATTEMPTS".equals(result)) {
            throw new LingCanvasFrameException(BaseCode.EMAIL_ERROR_COUNT_TOO_MANY.getCode(), "验证码错误次数过多，请重新获取");
        }
        if ("EXPIRED".equals(result)) {
            throw new LingCanvasFrameException(BaseCode.PARAMETER_ERROR.getCode(), "验证码已过期或不存在，请重新获取");
        }
        throw new LingCanvasFrameException(BaseCode.PARAMETER_ERROR.getCode(), "邮箱验证码不正确，请重新输入");
    }

    private void sendHtmlEmail(String to, String code) throws Exception {
        MimeMessage message = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
        helper.setFrom(fromAddress, "灵绘 LingCanvas");
        helper.setTo(to);
        helper.setSubject("【灵绘 LingCanvas】您的注册验证码：" + code);
        String plain = "您好，欢迎注册灵绘 LingCanvas。\n\n您的邮箱验证码是：" + code
                + "\n验证码 5 分钟内有效，请勿泄露给他人。\n如非本人操作，请忽略此邮件。";
        String html = """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <body style="margin:0;padding:32px 16px;background:#F5F7FA;font-family:-apple-system,BlinkMacSystemFont,'PingFang SC','Microsoft YaHei',sans-serif;color:#14161F;">
                  <div style="max-width:480px;margin:0 auto;background:#FFFFFF;border:1px solid #E5E9F0;border-radius:16px;padding:32px;box-shadow:0 8px 24px rgba(15,23,42,0.06);">
                    <div style="font-size:18px;font-weight:700;letter-spacing:-0.01em;color:#14161F;">灵绘 <span style="color:#64748B;font-weight:500;font-size:14px;">LingCanvas</span></div>
                    <h2 style="margin:20px 0 8px;font-size:20px;font-weight:600;">验证您的电子邮箱</h2>
                    <p style="margin:0 0 24px;font-size:14px;line-height:1.6;color:#475569;">感谢注册灵绘 AI 创作平台。请在注册页面输入下方 6 位数字验证码以完成账号验证（验证成功后即赠新手体验算力）：</p>
                    <div style="background:#F8FAFC;border:1px solid #E2E8F0;border-radius:12px;padding:20px;text-align:center;margin-bottom:24px;">
                      <span style="font-family:'JetBrains Mono',Consolas,monospace;font-size:34px;font-weight:700;letter-spacing:8px;color:#14161F;">%s</span>
                    </div>
                    <p style="margin:0;font-size:12px;line-height:1.6;color:#94A3B8;">验证码将在 <strong>5 分钟</strong>后失效，切勿向他人透露。如非本人操作，请直接忽略此邮件。</p>
                  </div>
                </body>
                </html>
                """.formatted(code);
        helper.setText(plain, html);
        mailSender.send(message);
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String maskEmail(String email) {
        int at = email.indexOf('@');
        if (at <= 1) return "***" + (at >= 0 ? email.substring(at) : "");
        return email.substring(0, Math.min(2, at)) + "***" + email.substring(at);
    }
}
