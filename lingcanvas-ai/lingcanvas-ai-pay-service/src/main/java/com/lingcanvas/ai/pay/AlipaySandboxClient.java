package com.lingcanvas.ai.pay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Self-contained Alipay OpenAPI 2.0 RSA2 (SHA256withRSA) client for Alipay Sandbox.
 * Uses GMT+8 (Asia/Shanghai) for all Alipay timestamps and time_expire fields.
 */
@Component
class AlipaySandboxClient {
    static final String CHANNEL = "ALIPAY_SANDBOX";
    private static final Logger LOG = LoggerFactory.getLogger(AlipaySandboxClient.class);
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter ALIPAY_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(BEIJING);

    private final ObjectMapper json;
    private final HttpClient http;
    private final String gatewayUrl;
    private final String appId;
    private final String returnUrl;
    private final String notifyUrl;
    private final PrivateKey privateKey;
    private final PublicKey alipayPublicKey;

    AlipaySandboxClient(
            ObjectMapper json,
            @Value("${AI_ALIPAY_GATEWAY:https://openapi-sandbox.dl.alipaydev.com/gateway.do}") String gatewayUrl,
            @Value("${AI_ALIPAY_APP_ID:}") String appId,
            @Value("${AI_ALIPAY_PRIVATE_KEY:}") String privateKeyPem,
            @Value("${AI_ALIPAY_PUBLIC_KEY:}") String alipayPublicKeyPem,
            @Value("${AI_ALIPAY_RETURN_URL:}") String returnUrl,
            @Value("${AI_ALIPAY_NOTIFY_URL:}") String notifyUrl) {
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        this.gatewayUrl = gatewayUrl.trim();
        this.appId = appId.trim();
        this.returnUrl = returnUrl.trim();
        this.notifyUrl = notifyUrl.trim();
        PrivateKey priv = null;
        PublicKey pub = null;
        if (!this.appId.isBlank() && !privateKeyPem.isBlank() && !alipayPublicKeyPem.isBlank()) {
            try {
                priv = parsePrivateKey(privateKeyPem);
                pub = parsePublicKey(alipayPublicKeyPem);
                LOG.info("Alipay Sandbox client initialized appId={} gateway={}", this.appId, this.gatewayUrl);
            } catch (Exception invalid) {
                LOG.error("Invalid Alipay Sandbox RSA2 keys; sandbox channel disabled", invalid);
            }
        }
        this.privateKey = priv;
        this.alipayPublicKey = pub;
    }

    boolean isConfigured() {
        return !appId.isBlank() && privateKey != null && alipayPublicKey != null;
    }

    String appId() {
        return appId;
    }

    static String fenToYuanString(long amountFen) {
        return BigDecimal.valueOf(amountFen, 2).toPlainString();
    }

    /**
     * Builds an auto-submitting HTML form for alipay.trade.page.pay (PC Web Checkout).
     * All timestamps are explicitly converted from UTC Instant to GMT+8 (Asia/Shanghai).
     */
    String buildPagePayForm(String outTradeNo, long amountFen, Instant expireAt, String subject) {
        requireConfigured();
        try {
            var biz = new LinkedHashMap<String, Object>();
            biz.put("out_trade_no", outTradeNo);
            biz.put("total_amount", fenToYuanString(amountFen));
            biz.put("subject", subject);
            biz.put("product_code", "FAST_INSTANT_TRADE_PAY");
            biz.put("time_expire", ALIPAY_TIME.format(expireAt));
            var params = baseParams("alipay.trade.page.pay", json.writeValueAsString(biz));
            if (!returnUrl.isBlank()) params.put("return_url", returnUrl);
            if (!notifyUrl.isBlank()) params.put("notify_url", notifyUrl);
            params.put("sign", sign(buildSignContent(params)));

            StringBuilder form = new StringBuilder();
            form.append("<form name=\"punchout_form\" method=\"post\" action=\"")
                    .append(escapeHtml(gatewayUrl + "?charset=utf-8"))
                    .append("\">\n");
            for (var entry : params.entrySet()) {
                form.append("<input type=\"hidden\" name=\"")
                        .append(escapeHtml(entry.getKey()))
                        .append("\" value=\"")
                        .append(escapeHtml(entry.getValue()))
                        .append("\">\n");
            }
            form.append("<input type=\"submit\" value=\"前往支付宝沙箱收银台\" style=\"display:none\">\n")
                    .append("</form>\n")
                    .append("<script>document.forms[0].submit();</script>");
            return form.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build Alipay page pay form", e);
        }
    }

    record QueryResult(String code, String subCode, String tradeStatus, String tradeNo, String totalAmount, String outTradeNo) {
        boolean isPaid() {
            return "10000".equals(code) && ("TRADE_SUCCESS".equals(tradeStatus) || "TRADE_FINISHED".equals(tradeStatus));
        }
        boolean isClosed() {
            return "10000".equals(code) && "TRADE_CLOSED".equals(tradeStatus);
        }
        boolean isNotExist() {
            return "40004".equals(code) && "ACQ.TRADE_NOT_EXIST".equals(subCode);
        }
        boolean isWaitBuyerPay() {
            return "10000".equals(code) && "WAIT_BUYER_PAY".equals(tradeStatus);
        }
    }

    QueryResult queryTrade(String outTradeNo) throws IOException, InterruptedException {
        requireConfigured();
        String biz = json.writeValueAsString(Map.of("out_trade_no", outTradeNo));
        JsonNode root = executeApi("alipay.trade.query", biz);
        JsonNode resp = root.path("alipay_trade_query_response");
        return new QueryResult(
                resp.path("code").asText(""),
                resp.path("sub_code").asText(""),
                resp.path("trade_status").asText(""),
                resp.path("trade_no").asText(null),
                resp.path("total_amount").asText(null),
                resp.path("out_trade_no").asText(null));
    }

    boolean closeTrade(String outTradeNo) throws IOException, InterruptedException {
        requireConfigured();
        String biz = json.writeValueAsString(Map.of("out_trade_no", outTradeNo));
        JsonNode root = executeApi("alipay.trade.close", biz);
        JsonNode resp = root.path("alipay_trade_close_response");
        String code = resp.path("code").asText("");
        String subCode = resp.path("sub_code").asText("");
        return "10000".equals(code)
                || ("40004".equals(code) && ("ACQ.TRADE_NOT_EXIST".equals(subCode) || "ACQ.TRADE_STATUS_ERROR".equals(subCode)));
    }

    boolean verifyNotify(Map<String, String> formParams) {
        if (!isConfigured() || formParams == null) return false;
        String sign = formParams.get("sign");
        if (sign == null || sign.isBlank()) return false;
        var sorted = new TreeMap<String, String>();
        for (var entry : formParams.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k == null || v == null || v.isEmpty() || "sign".equals(k) || "sign_type".equals(k)) continue;
            sorted.put(k, v);
        }
        String content = buildSignContent(sorted);
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(alipayPublicKey);
            verifier.update(content.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(Base64.getDecoder().decode(sign));
        } catch (Exception invalid) {
            return false;
        }
    }

    private JsonNode executeApi(String method, String bizContent) throws IOException, InterruptedException {
        var params = baseParams(method, bizContent);
        try {
            params.put("sign", sign(buildSignContent(params)));
        } catch (Exception e) {
            throw new IOException("Failed to sign Alipay request", e);
        }
        String formBody = params.entrySet().stream()
                .map(e -> encodeUrl(e.getKey()) + "=" + encodeUrl(e.getValue()))
                .collect(Collectors.joining("&"));
        var request = HttpRequest.newBuilder(URI.create(gatewayUrl + "?charset=utf-8"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded;charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IOException("Alipay gateway returned HTTP " + response.statusCode());
        }
        return json.readTree(response.body());
    }

    private TreeMap<String, String> baseParams(String method, String bizContent) {
        var params = new TreeMap<String, String>();
        params.put("app_id", appId);
        params.put("method", method);
        params.put("format", "JSON");
        params.put("charset", "utf-8");
        params.put("sign_type", "RSA2");
        params.put("timestamp", ALIPAY_TIME.format(Instant.now()));
        params.put("version", "1.0");
        params.put("biz_content", bizContent);
        return params;
    }

    private String sign(String content) throws Exception {
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(privateKey);
        signature.update(content.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(signature.sign());
    }

    private static String buildSignContent(Map<String, String> sorted) {
        return sorted.entrySet().stream()
                .filter(e -> e.getValue() != null && !e.getValue().isEmpty())
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("&"));
    }

    private void requireConfigured() {
        if (!isConfigured()) throw new IllegalStateException("Alipay Sandbox credentials are not configured");
    }

    private static PrivateKey parsePrivateKey(String raw) throws Exception {
        String clean = raw.replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replace("\\n", "")
                .replaceAll("\\s+", "");
        byte[] decoded = Base64.getDecoder().decode(clean);
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(decoded));
    }

    private static PublicKey parsePublicKey(String raw) throws Exception {
        String clean = raw.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replace("\\n", "")
                .replaceAll("\\s+", "");
        byte[] decoded = Base64.getDecoder().decode(clean);
        return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(decoded));
    }

    private static String encodeUrl(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }
}
