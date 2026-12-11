package net.indrava;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IndravaClientTest {
    record Seen(String method, String uri, String auth, String contentType, String idempotency, String body) {}

    record Answer(int status, String body, String retryAfter, String nextCursor) {
        Answer(int status, String body, String retryAfter) {
            this(status, body, retryAfter, null);
        }
    }

    private HttpServer server;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final List<Answer> answers = new ArrayList<>();
    private final List<Duration> slept = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seen.add(new Seen(ex.getRequestMethod(), ex.getRequestURI().toString(), ex.getRequestHeaders().getFirst("Authorization"),
                    ex.getRequestHeaders().getFirst("Content-Type"), ex.getRequestHeaders().getFirst("Idempotency-Key"),
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            Answer a = answers.remove(0);
            if (a.retryAfter() != null) {
                ex.getResponseHeaders().add("Retry-After", a.retryAfter());
            }
            if (a.nextCursor() != null) {
                ex.getResponseHeaders().add("X-Next-Cursor", a.nextCursor());
            }
            byte[] out = a.body().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(a.status(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                ex.getResponseBody().write(out);
            }
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private IndravaClient client() {
        return IndravaClient.builder().apiKey("secret").baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/").sleeper(slept::add).build();
    }

    private void answer(int status, String body) {
        answers.add(new Answer(status, body, null));
    }

    @Test
    void everyOperationHasAMethod() {
        int count = 0;
        for (Class<?> c : Api.class.getDeclaredClasses()) {
            for (var m : c.getDeclaredMethods()) {
                if (m.getParameterCount() == 1) {
                    count++;
                }
            }
        }
        assertEquals(Operations.TABLE.length, count);
        assertTrue(count > 200);
    }

    @Test
    void buildRequest() {
        var get = IndravaClient.buildRequest("posts.get", Map.of("id", "a/b"));
        assertEquals("GET", get.method());
        assertEquals("/posts/a%2Fb", get.path());
        var list = IndravaClient.buildRequest("posts.list", Map.of("status", List.of("draft", "failed"), "limit", 5));
        assertTrue(list.path().contains("status%5B%5D=draft"), list.path());
        assertTrue(list.path().contains("limit=5"));
        var save = IndravaClient.buildRequest("posts.save", Map.of("action", "draft", "parts", List.of(), "targets", List.of()));
        assertTrue(save.body().contains("\"action\":\"draft\""));
        assertThrows(IllegalArgumentException.class, () -> IndravaClient.buildRequest("posts.get", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> IndravaClient.buildRequest("nope.nope", Map.of()));
    }

    @Test
    void sendsBearerAndJson() throws Exception {
        answer(200, "{\"id\":\"p1\"}");
        JsonNode out = client().call("posts.save", Map.of("action", "draft", "parts", List.of(), "targets", List.of()), Map.of("Idempotency-Key", "k1"));
        assertEquals("p1", out.get("id").asText());
        Seen s = seen.get(0);
        assertEquals("POST", s.method());
        assertEquals("/api/v1/posts", s.uri());
        assertEquals("Bearer secret", s.auth());
        assertEquals("k1", s.idempotency());
        assertEquals("application/json", s.contentType());
        assertEquals("draft", new ObjectMapper().readTree(s.body()).get("action").asText());
    }

    @Test
    void errorCarriesStatusAndBody() {
        answer(402, "{\"code\":\"PLAN_LIMIT_REACHED\",\"message\":\"Upgrade\"}");
        IndravaException e = assertThrows(IndravaException.class, () -> client().posts.get(Map.of("id", "x")));
        assertEquals(402, e.status());
        assertEquals("PLAN_LIMIT_REACHED", e.code());
        assertEquals("Upgrade", e.getMessage());
    }

    @Test
    void retriesOn429WithRetryAfter() {
        answers.add(new Answer(429, "{}", "3"));
        answer(200, "{\"ok\":true}");
        assertTrue(client().info.me().get("ok").asBoolean());
        assertEquals(List.of(Duration.ofSeconds(3)), slept);
        assertEquals(2, seen.size());
    }

    @Test
    void givesUpAfterMaxRetries() {
        answers.add(new Answer(429, "{}", "1"));
        answers.add(new Answer(429, "{}", "1"));
        answers.add(new Answer(429, "{}", "1"));
        IndravaException e = assertThrows(IndravaException.class, () -> client().info.me());
        assertEquals(429, e.status());
        assertEquals(1.0, e.retryAfter());
        assertEquals(3, seen.size());
    }

    @Test
    void pagesFollowTheCursor() {
        answer(200, "[{\"id\":\"a\"},{\"id\":\"b\"}]");
        answer(200, "[{\"id\":\"c\"}]");
        List<String> ids = new ArrayList<>();
        for (JsonNode p : client().pages("posts.list", Map.of("limit", 2))) {
            ids.add(p.get("id").asText());
        }
        assertEquals(List.of("a", "b", "c"), ids);
        assertTrue(seen.get(1).uri().contains("cursor=b"), seen.get(1).uri());
    }

    @Test
    void uploadIsMultipartOutsideTheApiPrefix() {
        answer(200, "{\"id\":\"m1\"}");
        client().upload("bytes".getBytes(StandardCharsets.UTF_8), "a\"b.png", "image/png", "c1");
        Seen s = seen.get(0);
        assertEquals("/media/upload?clientId=c1", s.uri());
        assertTrue(s.contentType().startsWith("multipart/form-data; boundary="));
        assertTrue(s.body().contains("filename=\"a_b.png\""));
    }

    @Test
    void pagesFollowXNextCursor() {
        answers.add(new Answer(200, "[{\"id\":\"a\"}]", null, "n1"));
        answer(200, "[]");
        List<String> ids = new ArrayList<>();
        for (JsonNode p : client().pages("posts.list", Map.of("limit", 2))) {
            ids.add(p.get("id").asText());
        }
        assertEquals(List.of("a"), ids);
        assertTrue(seen.get(1).uri().contains("cursor=n1"), seen.get(1).uri());
    }

    @Test
    void waitUntilSettled() {
        answer(200, "{\"status\":\"scheduled\"}");
        answer(200, "{\"status\":\"partial\"}");
        assertEquals("partial", client().waitUntilSettled("p1", Duration.ofMinutes(1)).get("status").asText());
        assertEquals(List.of(Duration.ofSeconds(2)), slept);
    }

    @Test
    void matchChannels() throws Exception {
        ObjectMapper m = new ObjectMapper();
        JsonNode chs = m.readTree("[{\"id\":\"c1\",\"name\":\"Crossly\",\"provider\":\"instagram\",\"handle\":\"crosslycommerce\"},"
                + "{\"id\":\"c2\",\"name\":\"Crossly\",\"provider\":\"tiktok\",\"handle\":null},"
                + "{\"id\":\"c3\",\"name\":\"Partners\",\"provider\":\"discord-broadcast\",\"broadcast\":true}]");
        JsonNode sets = m.readTree("[{\"name\":\"Launch\",\"channelIds\":[\"c2\"]}]");
        assertEquals(List.of("c1"), IndravaClient.matchChannels("@crosslycommerce", chs, sets));
        assertEquals(List.of("c2"), IndravaClient.matchChannels("tiktok", chs, sets));
        assertEquals(List.of("c2"), IndravaClient.matchChannels("launch", chs, sets));
        assertEquals(List.of("c1", "c2"), IndravaClient.matchChannels("all", chs, sets));
        assertEquals(List.of("c1", "c2", "c3"), IndravaClient.matchChannels("all+broadcast", chs, sets));
        assertEquals(List.of("c3"), IndravaClient.matchChannels("partners", chs, sets));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> IndravaClient.matchChannels("crossly", chs, sets)).getMessage().contains("matches 2"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> IndravaClient.matchChannels("x", chs, sets)).getMessage().contains("No channel"));
    }

    @Test
    void resolveChannels() {
        answer(200, "[{\"id\":\"c1\",\"name\":\"A\",\"provider\":\"x\",\"handle\":\"a\"}]");
        answer(200, "[{\"id\":\"s\",\"name\":\"S\",\"channelIds\":[\"c1\"]}]");
        assertEquals(List.of("c1"), client().resolveChannels(List.of("x", "S", "@a")));
        assertTrue(seen.get(0).uri().contains("status=active"));
    }

    @Test
    void waitForMediaWaitsOut404() {
        answer(404, "{}");
        answer(200, "{\"id\":\"m1\"}");
        assertEquals("m1", client().waitForMedia("m1", Duration.ofMinutes(1)).get("id").asText());
    }

    @Test
    void importUrl() {
        answer(200, "{\"id\":\"m1\"}");
        client().importUrl("https://x.test/a.png", Map.of());
        assertTrue(seen.get(0).body().contains("\"url\":\"https://x.test/a.png\""));
    }

    @Test
    void uploadFileResumesAfterA409() throws Exception {
        java.nio.file.Path f = java.nio.file.Files.createTempFile("up", ".bin");
        java.nio.file.Files.writeString(f, "abcdef");
        answer(200, "{\"id\":\"u1\",\"chunkBytes\":4,\"direct\":false}");
        answer(409, "{\"offset\":2}");
        answer(200, "{\"offset\":6}");
        answer(200, "{\"id\":\"m1\"}");
        List<Long> sent = new ArrayList<>();
        JsonNode out = client().uploadFile(f, null, null, null, p -> sent.add(p.sent()));
        java.nio.file.Files.delete(f);
        assertEquals("m1", out.get("id").asText());
        assertEquals(List.of(2L, 6L), sent);
        assertEquals("cdef", seen.get(2).body());
        assertEquals("/media/uploads/u1/complete", seen.get(3).uri());
    }

    @Test
    void emptyAnswerIsNull() {
        answer(204, "");
        assertEquals(null, client().call("info.me", Map.of()));
    }
}
