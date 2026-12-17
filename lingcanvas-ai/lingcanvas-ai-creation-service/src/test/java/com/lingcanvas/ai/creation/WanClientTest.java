package com.lingcanvas.ai.creation;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.*;
import okio.Buffer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WanClientTest {
    private final ObjectMapper json = new ObjectMapper();

    private WanClient client(Interceptor fixture) {
        return new WanClient(json,new OkHttpClient.Builder().addInterceptor(fixture),
                "test", "fixture", 1, 1, 14);
    }

    private Response reply(Request req, int status, byte[] data) {
        return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture").body(ResponseBody.create(data,null)).build();
    }

    @Test
    void asynchronousContractAndPrivateDownload() throws Exception {
        var calls = new AtomicInteger();
        byte[] image = new DemoImageGenerator().render("sun");
        var client = client(chain -> {
            Request req = chain.request();
            switch (calls.incrementAndGet()) {
                case 1 -> {
                    assertTrue(req.body().isOneShot());
                    assertEquals("POST",req.method());
                    assertEquals("enable",req.header("X-DashScope-Async"));
                    assertEquals("Bearer fixture",req.header("Authorization"));
                    assertEquals("/api/v1/services/aigc/text2image/image-synthesis",req.url().encodedPath());
                    Buffer buffer = new Buffer();
                    req.body().writeTo(buffer);
                    var body = json.readTree(buffer.readByteArray());
                    assertEquals("sun",body.at("/input/prompt").asText());
                    assertEquals("wan2.2-t2i-flash",body.path("model").asText());
                    assertEquals(1,body.at("/parameters/n").asInt());
                    assertEquals("768*768",body.at("/parameters/size").asText());
                    return reply(req,200,"""
                        {"request_id":"req-1","output":{"task_id":"abc-123","task_status":"PENDING"}}
                        """.getBytes());
                }
                case 2 -> {
                    assertEquals("/api/v1/tasks/abc-123",req.url().encodedPath());
                    return reply(req,200,"""
                        {"usage":{"image_count":1},"output":{"task_id":"abc-123","task_status":"SUCCEEDED","results":[
                        {"url":"https://dashscope-result-bj.oss-cn-beijing.aliyuncs.com/a.png?Expires=42"}]}}
                        """.getBytes());
                }
                default -> {
                    assertNull(req.header("Authorization"));
                    return reply(req,200,image);
                }
            }
        });
        var receipt = client.submit("sun", () -> true);
        assertEquals("req-1",receipt.requestId());
        var result = client.poll(receipt.upstream());
        assertEquals(1,result.images());
        assertEquals(2,calls.get());
        assertArrayEquals(image,client.download(result.location()));
        assertEquals(3,calls.get());
    }

    @Test
    void malformedAndUncertainResponsesDoNotLookLikeConfirmedRejections() throws Exception {
        var calls = new AtomicInteger();
        var client = client(chain -> {
            calls.incrementAndGet();
            return reply(chain.request(),503,new byte[0]);
        });
        assertEquals(IOException.class,assertThrows(IOException.class,()->client.submit("test", () -> true)).getClass());
        assertEquals(1,calls.get());
        assertTrue(client(chain->reply(chain.request(),400,new byte[0])).submit("test", () -> true).rejected());
        var invalid = client(chain->reply(chain.request(),200,"""
            {"output":{"task_id":"abc","task_status":"SUCCEEDED","results":[{"url":"https://example.org/a.png"}]}}
            """.getBytes())).poll("abc");
        assertEquals("SUCCEEDED", invalid.state());
        assertThrows(IOException.class,()->client.download(invalid.location()));
    }

    @Test
    void expiredLeaseCannotWritePaidRequestBody() {
        var bytes = new Buffer();
        var client = client(chain -> {
            chain.request().body().writeTo(bytes);
            throw new AssertionError("Stale request was written");
        });
        assertThrows(WanClient.SubmissionNotSent.class, () -> client.submit("sun", () -> false));
        assertThrows(WanClient.SubmissionNotSent.class, () -> client.submit("sun", () -> {
            throw new IllegalStateException("Database unavailable");
        }));
        assertEquals(0, bytes.size());
    }

    @Test
    void retryAfterAcceptsSecondsAndAnHttpDate() {
        assertEquals(10,WanClient.retryDelay("10"));
        assertEquals(10,WanClient.retryDelay("invalid"));
        assertEquals(Integer.MAX_VALUE,WanClient.retryDelay("99999999999999999999"));
        var date = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(2);
        int delay = WanClient.retryDelay(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(date));
        assertTrue(delay>=115 && delay<=121);
    }

    @Test
    void losingTheResponseAfterBodyWriteIsStillUncertain() {
        var bytes = new Buffer();
        var client = client(chain -> {
            chain.request().body().writeTo(bytes);
            throw new IOException("Connection closed during response");
        });
        var failure = assertThrows(IOException.class, () -> client.submit("sun", () -> true));
        assertFalse(failure instanceof WanClient.SubmissionNotSent);
        assertTrue(bytes.size()>0);
    }

    @Test
    void disabledByDefaultAndRejectsIncompleteTrial() {
        assertEquals(0,new WanClient(json,false,"","",7,1,14).user);
        assertFalse(new WanClient(json,false,"test","",7,1,14).canPoll("test"));
        assertTrue(new WanClient(json,false,"test","fixture",7,1,14).canPoll("test"));
        assertThrows(IllegalArgumentException.class,()->new WanClient(json,true,"test","",7,1,14));
        assertThrows(IllegalArgumentException.class,()->new WanClient(json,true,"test","fixture",7,1,13));
    }
}
