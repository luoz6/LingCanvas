package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Real Banana 3 (Google Gemini Image Generation / Nano Banana) cloud client.
 * Compatible with official Google Gemini API and any Gemini-format relay endpoint.
 */
@Component
class BananaImageClient {
    private static final Logger LOG = LoggerFactory.getLogger(BananaImageClient.class);

    private final ObjectMapper json;
    private final HttpClient http;
    private final boolean enabled;
    private final String baseUrl;
    private final String apiKey;
    private final String model;

    BananaImageClient(
            ObjectMapper json,
            @Value("${AI_BANANA_ENABLED:false}") boolean enabled,
            @Value("${AI_BANANA_BASE_URL:https://generativelanguage.googleapis.com}") String baseUrl,
            @Value("${AI_BANANA_API_KEY:}") String apiKey,
            @Value("${AI_BANANA_MODEL:gemini-2.5-flash-image}") String model) {
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null || model.isBlank() ? "gemini-2.5-flash-image" : model.trim();
        this.enabled = enabled && !this.apiKey.isBlank();
        if (this.enabled) {
            LOG.info("Banana 3 cloud image provider enabled model={} baseUrl={}", this.model, this.baseUrl);
        }
    }

    boolean isEnabled() {
        return enabled;
    }

    byte[] generatePng(String prompt) throws IOException, InterruptedException {
        if (!enabled) throw new IOException("Banana 3 cloud image provider is not enabled");
        String endpoint = baseUrl + "/v1beta/models/" + URLEncoder.encode(model, StandardCharsets.UTF_8)
                + ":generateContent?key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
        var payload = Map.of(
                "contents", List.of(Map.of(
                        "role", "user",
                        "parts", List.of(Map.of("text", prompt)))),
                "generationConfig", Map.of(
                        "responseModalities", List.of("IMAGE", "TEXT")));
        String body = json.writeValueAsString(payload);
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Banana 3 upstream returned HTTP " + response.statusCode());
        }
        JsonNode root = json.readTree(response.body());
        JsonNode parts = root.at("/candidates/0/content/parts");
        if (parts.isArray()) {
            for (JsonNode part : parts) {
                JsonNode inline = part.has("inlineData") ? part.get("inlineData") : part.get("inline_data");
                if (inline != null && inline.has("data")) {
                    byte[] rawImage = Base64.getDecoder().decode(inline.get("data").asText());
                    return normalizeToPng(rawImage);
                }
            }
        }
        throw new IOException("Banana 3 response did not contain image data");
    }

    private static byte[] normalizeToPng(byte[] raw) throws IOException {
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(raw));
        if (img == null) throw new IOException("Unreadable image bytes from Banana 3");
        int maxEdge = 1024;
        BufferedImage target = img;
        if (img.getWidth() > maxEdge || img.getHeight() > maxEdge) {
            double scale = Math.min((double) maxEdge / img.getWidth(), (double) maxEdge / img.getHeight());
            int w = Math.max(1, (int) Math.round(img.getWidth() * scale));
            int h = Math.max(1, (int) Math.round(img.getHeight() * scale));
            target = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = target.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.drawImage(img, 0, 0, w, h, null);
            } finally {
                g.dispose();
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(target, "png", out);
        byte[] bytes = out.toByteArray();
        ImagePayload.checkSize(bytes.length);
        return bytes;
    }
}
