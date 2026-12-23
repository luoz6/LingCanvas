package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;

final class CreationTitles {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> ALLOWED_SUBJECT_KEYS = List.of("subject", "title", "topic", "scene");
    private static final int MAX_SUMMARY_LENGTH = 24;

    private CreationTitles() {}

    static String appTitle(Long appId) {
        if (appId == null) return null;
        return switch (appId.intValue()) {
            case 101 -> "灵感插画";
            case 102 -> "商品场景";
            default -> null;
        };
    }

    static String subjectSummary(String fieldsJson) {
        if (fieldsJson == null || fieldsJson.isBlank()) return null;
        try {
            JsonNode root = JSON.readTree(fieldsJson);
            if (!root.isObject()) return null;
            for (String key : ALLOWED_SUBJECT_KEYS) {
                JsonNode node = root.get(key);
                if (node != null && node.isTextual()) {
                    String cleaned = sanitize(node.asText());
                    if (cleaned != null) return cleaned;
                }
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String sanitize(String raw) {
        if (raw == null) return null;
        String collapsed = raw.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        if (collapsed.isEmpty()) return null;
        if (collapsed.codePointCount(0, collapsed.length()) <= MAX_SUMMARY_LENGTH) {
            return collapsed;
        }
        int endIndex = collapsed.offsetByCodePoints(0, MAX_SUMMARY_LENGTH);
        return collapsed.substring(0, endIndex) + "…";
    }
}
