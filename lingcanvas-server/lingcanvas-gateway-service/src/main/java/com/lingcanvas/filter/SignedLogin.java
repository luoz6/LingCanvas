package com.lingcanvas.filter;

import com.lingcanvas.enums.BaseCode;
import com.lingcanvas.exception.LingCanvasFrameException;
import com.lingcanvas.util.RsaSignTool;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

import java.util.HashMap;
import java.util.Map;

import static com.lingcanvas.constant.GatewayConstant.*;

/** Only for the signed login route. Keep the original field name and JSON bytes for verification. */
record SignedLogin(String code, String field, String body, String signature) {
    private static final ObjectReader JSON = new ObjectMapper().readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static SignedLogin parse(String raw) {
        JsonNode envelope = object(raw);
        String field = envelope.has(BUSINESS_BODY) ? BUSINESS_BODY : REQUEST_BODY;
        if (envelope.size() != 3) {
            throw invalid();
        }
        return new SignedLogin(text(envelope, CODE), field, text(envelope, field), text(envelope, "sign"));
    }

    void verify(String signPublicKey, boolean registering) {
        verifyOperation(signPublicKey, registering ? "register" : null);
    }

    void verifyOperation(String signPublicKey, String expectedOperation) {
        // The shared verifier removes the signature from its input.
        var params = new HashMap<>(Map.of(CODE, code, field, body, "sign", signature));
        JsonNode payload = object(body);
        boolean operationOk = expectedOperation == null
                ? !payload.has("operation")
                : expectedOperation.equals(payload.path("operation").textValue());
        if (signPublicKey == null || signPublicKey.isBlank()
                || !RsaSignTool.verifyRsaSign256(params, signPublicKey)
                || !code.equals(text(payload, CODE))
                || !operationOk) {
            throw invalid();
        }
    }

    private static JsonNode object(String raw) {
        try {
            JsonNode value = JSON.readTree(raw);
            if (value != null && value.isObject()) {
                return value;
            }
        } catch (JsonProcessingException ignored) {
            // Never include passwords or raw request bodies in errors.
        }
        throw invalid();
    }

    private static String text(JsonNode object, String key) {
        String value = object.path(key).textValue();
        if (value == null || value.isBlank()) {
            throw invalid();
        }
        return value;
    }

    private static LingCanvasFrameException invalid() {
        return new LingCanvasFrameException(BaseCode.RSA_SIGN_ERROR);
    }
}
