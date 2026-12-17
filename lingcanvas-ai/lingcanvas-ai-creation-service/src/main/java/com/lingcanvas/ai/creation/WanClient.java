package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Beijing trial. An ambiguous POST must never be retried. */
@Component
class WanClient {
    static final String MODEL = "wan2.2-t2i-flash";
    private static final Set<String> RESULT_HOSTS = Set.of("dashscope-result-bj.oss-cn-beijing.aliyuncs.com",
            "dashscope-result-wlcb.oss-cn-wulanchabu.aliyuncs.com");
    private final String api;
    private final String key;
    private final ObjectMapper json;
    private final OkHttpClient http;
    final String workspace;
    final long user;
    final int maxTasks;
    final int budgetFen;

    @Autowired
    WanClient(ObjectMapper json, @Value("${AI_WAN_ENABLED:false}") boolean enabled,
              @Value("${AI_WAN_WORKSPACE:}") String workspace, @Value("${AI_WAN_KEY:}") String key,
              @Value("${AI_WAN_USER:0}") long user, @Value("${AI_WAN_MAX_TASKS:0}") int maxTasks,
              @Value("${AI_WAN_BUDGET_FEN:0}") int budgetFen) {
        this(json, new OkHttpClient.Builder(), workspace, key, enabled ? user : 0, maxTasks, budgetFen);
        if (enabled && (user <= 0 || !workspace.matches("[a-z0-9][a-z0-9-]{0,62}") || key.isBlank()
                || maxTasks <= 0 || budgetFen < 14)) throw new IllegalArgumentException("Incomplete Wan trial settings");
    }

    WanClient(ObjectMapper json, OkHttpClient.Builder builder, String workspace, String key,
              long user, int maxTasks, int budgetFen) {
        this.workspace = workspace;
        this.api = "https://" + workspace + ".cn-beijing.maas.aliyuncs.com/api/v1/";
        this.key = key;
        this.json = json;
        this.user = user;
        this.maxTasks = maxTasks;
        this.budgetFen = budgetFen;
        this.http = builder.retryOnConnectionFailure(false).followRedirects(false)
                .callTimeout(20, TimeUnit.SECONDS).build();
    }

    boolean canPoll(String originalWorkspace) {
        return workspace.equals(originalWorkspace) && workspace.matches("[a-z0-9][a-z0-9-]{0,62}") && !key.isBlank();
    }


    record Receipt(String upstream, String requestId, boolean rejected, boolean notSent, Integer retrySeconds) {
        // Also accepts journals written by earlier releases, where the last two fields are absent.
        Receipt(String upstream, String requestId, boolean rejected) {
            this(upstream, requestId, rejected, false, null);
        }
    }
    static final class SubmissionNotSent extends IOException {
        SubmissionNotSent(Throwable cause) {
            super("Submission authorization unavailable before body write", cause);
        }
    }
    record Result(String state, String location, String requestId, Integer images, boolean providerFault) {
        Result(String state,String location,String requestId,Integer images) {
            this(state,location,requestId,images,false);
        }
    }

    Receipt submit(String prompt, BooleanSupplier stillAuthorized) throws IOException {
        if (user <= 0) throw new IOException("Wan submissions disabled");
        byte[] data = json.writeValueAsBytes(Map.of("model", MODEL, "input", Map.of("prompt",prompt),
                "parameters", Map.of("n",1,"size","768*768","prompt_extend",false)));
        var body = new RequestBody() {
            @Override public MediaType contentType() { return MediaType.get("application/json"); }
            @Override public boolean isOneShot() { return true; }
            @Override public long contentLength() { return data.length; }
            @Override public void writeTo(okio.BufferedSink sink) throws IOException {
                requireAuthorization(stillAuthorized);
                sink.write(data);
            }
        };
        var request = apiRequest("services/aigc/text2image/image-synthesis").header("X-DashScope-Async","enable")
                .post(body).build();
        try (Response response = http.newCall(request).execute()) {
            boolean rejected = Set.of(400,401,403,422,429).contains(response.code());
            if (response.code()==429) {
                // The response status itself proves non-acceptance. Do not wait for its body.
                return new Receipt(null,null,true,false,retryDelay(response.header("Retry-After")));
            }
            if (!rejected && !response.isSuccessful()) throw new IOException("Unexpected upstream status");
            JsonNode root;
            try {
                root = json.readTree(readBody(response, 128 * 1024));
            } catch (IOException failure) {
                if (rejected) return new Receipt(null,null,true);
                throw failure;
            }
            if (rejected) return new Receipt(null,requestId(root),true);
            if (root == null) return new Receipt(null,null,false);
            String id = root.at("/output/task_id").textValue();
            if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) {
                return new Receipt(null,requestId(root),false);
            }
            return new Receipt(id,requestId(root),false);
        }
    }

    static void requireAuthorization(BooleanSupplier stillAuthorized) throws SubmissionNotSent {
        boolean permitted;
        try {
            permitted = stillAuthorized.getAsBoolean();
        } catch (RuntimeException unavailable) {
            throw new SubmissionNotSent(unavailable);
        }
        if (!permitted) throw new SubmissionNotSent(null);
    }

    private String requestId(JsonNode root) {
        if (root == null) return null;
        String value = root.path("request_id").textValue();
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}") ? value : null;
    }

    static int retryDelay(String value) {
        if (value == null) return 10;
        value = value.strip();
        if (value.matches("[0-9]+")) {
            try {
                return (int) Math.max(1, Math.min(Long.parseLong(value), Integer.MAX_VALUE));
            } catch (NumberFormatException tooLarge) {
                return Integer.MAX_VALUE;
            }
        }
        try {
            Instant due = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return (int) Math.max(1, Math.min(Duration.between(Instant.now(), due).getSeconds()+1, Integer.MAX_VALUE));
        } catch (DateTimeParseException invalid) {
            return 10;
        }
    }

    Result poll(String id) throws IOException {
        if (!id.matches("[A-Za-z0-9_-]{1,128}")) throw new IOException("Invalid upstream ID");
        var root = response(apiRequest("tasks/" + id).build());
        var output = root.path("output");
        if (!id.equals(output.path("task_id").textValue())) throw new IOException("Mismatched upstream ID");
        String state = output.path("task_status").asText("");
        var results = output.path("results");
        var count = root.at("/usage/image_count");
        String location = results.isArray() && results.size()==1 ? results.get(0).path("url").textValue() : null;
        // Only report explicit infrastructure errors. Other FAILED results may be request-specific.
        boolean providerFault="FAILED".equals(state) && switch (output.path("code").asText("")) {
            case "InternalError", "ServiceUnavailable" -> true;
            default -> false;
        };
        return new Result(state, location != null && location.length() <= 8192 ? location : null,
                requestId(root), count.isIntegralNumber() && count.canConvertToInt() && count.intValue()>=0 ? count.intValue() : null,
                providerFault);
    }

    byte[] download(String location) throws IOException {
        HttpUrl url = location == null ? null : HttpUrl.parse(location);
        if (url == null || !url.isHttps() || url.port()!=443 || !RESULT_HOSTS.contains(url.host())) {
            throw new IOException("Unsupported result location");
        }
        // Signed object GET never carries the API authorization header.
        byte[] png = read(new Request.Builder().url(url).build(), ImagePayload.MAX_BYTES);
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(png))) {
            var reader = ImageIO.getImageReadersByFormatName("PNG").next();
            try {
                reader.setInput(input);
                if (reader.getWidth(0)!=768 || reader.getHeight(0)!=768 || reader.read(0)==null) {
                    throw new IOException("Invalid generated image");
                }
            } finally {
                reader.dispose();
            }
        }
        return png;
    }

    private Request.Builder apiRequest(String path) {
        return new Request.Builder().url(api + path).header("Authorization","Bearer " + key);
    }

    private JsonNode response(Request request) throws IOException {
        return json.readTree(read(request, 128 * 1024));
    }

    private byte[] read(Request request, int limit) throws IOException {
        try (Response response = http.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("Unexpected upstream status");
            return readBody(response,limit);
        }
    }

    private byte[] readBody(Response response, int limit) throws IOException {
        if (response.body()==null) throw new IOException("Missing upstream response");
        byte[] data = response.body().byteStream().readNBytes(limit+1);
        if (data.length > limit) throw new IOException("Oversized upstream response");
        return data;
    }
}
