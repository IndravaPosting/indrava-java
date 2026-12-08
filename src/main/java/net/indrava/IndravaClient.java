package net.indrava;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Indrava API client. {@code IndravaClient.create()} reads INDRAVA_API_KEY; every operation is
 * {@code client.posts.list(Map.of("limit", 10))} or {@code client.call("posts.list", input)}.
 */
public final class IndravaClient extends Api {
    public static final String VERSION = "0.1.0";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\w+)}");

    private final String apiKey;
    private final String baseUrl;
    private final int maxRetries;
    private final Duration timeout;
    private final HttpClient http;
    private final Consumer<Duration> sleeper;

    private IndravaClient(Builder b) {
        String key = b.apiKey != null ? b.apiKey : System.getenv("INDRAVA_API_KEY");
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("No API key: pass one or set INDRAVA_API_KEY");
        }
        String base = b.baseUrl != null ? b.baseUrl : System.getenv("INDRAVA_BASE_URL");
        this.apiKey = key;
        this.baseUrl = (base == null || base.isEmpty() ? "https://api.indrava.net" : base).replaceAll("/+$", "");
        this.maxRetries = b.maxRetries;
        this.timeout = b.timeout;
        this.http = b.http != null ? b.http : HttpClient.newHttpClient();
        this.sleeper = b.sleeper != null ? b.sleeper : d -> {
            try {
                Thread.sleep(d.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    /** A client configured from the environment. */
    public static IndravaClient create() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String apiKey;
        private String baseUrl;
        private int maxRetries = 2;
        private Duration timeout = Duration.ofSeconds(30);
        private HttpClient http;
        private Consumer<Duration> sleeper;

        /** An API key or OAuth access token; default: the INDRAVA_API_KEY environment variable. */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        /** The API origin without /api/v1; default: INDRAVA_BASE_URL, else https://api.indrava.net. */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /** How often a 429 is retried after its Retry-After; default 2. */
        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Builder httpClient(HttpClient http) {
            this.http = http;
            return this;
        }

        /** Replaces the wait between retries (tests). */
        public Builder sleeper(Consumer<Duration> sleeper) {
            this.sleeper = sleeper;
            return this;
        }

        public IndravaClient build() {
            return new IndravaClient(this);
        }
    }

    /** The HTTP request of an operation: method, path under /api/v1 with its query string, JSON body or null. */
    record Built(String method, String path, String body) {}

    static Built buildRequest(String operation, Map<String, ?> input) {
        String[] op = null;
        for (String[] row : Operations.TABLE) {
            if (row[0].equals(operation)) {
                op = row;
                break;
            }
        }
        if (op == null) {
            throw new IllegalArgumentException("Unknown operation: " + operation);
        }
        Map<String, Object> rest = new LinkedHashMap<>(input == null ? Map.of() : input);
        Matcher m = PLACEHOLDER.matcher(op[2]);
        StringBuilder path = new StringBuilder();
        while (m.find()) {
            Object v = rest.remove(m.group(1));
            if (v == null || v.toString().isEmpty()) {
                throw new IllegalArgumentException(operation + " needs " + m.group(1));
            }
            m.appendReplacement(path, Matcher.quoteReplacement(encode(v.toString())));
        }
        m.appendTail(path);
        List<String> queryNames = List.of(op).subList(3, op.length);
        List<String> pairs = new ArrayList<>();
        Map<String, Object> body = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : rest.entrySet()) {
            if (queryNames.contains(e.getKey())) {
                query(pairs, e.getKey(), e.getValue());
            } else if (e.getValue() != null) {
                body.put(e.getKey(), e.getValue());
            }
        }
        if (!pairs.isEmpty()) {
            path.append('?').append(String.join("&", pairs));
        }
        String json = null;
        if (!op[1].equals("GET") && !body.isEmpty()) {
            try {
                json = JSON.writeValueAsString(body);
            } catch (IOException e) {
                throw new IllegalArgumentException("Input is not JSON: " + e.getMessage(), e);
            }
        }
        return new Built(op[1], path.toString(), json);
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** {@code a[]=1&b[c]=2}: the bracket form the API reads arrays and objects from. */
    @SuppressWarnings("unchecked")
    private static void query(List<String> pairs, String name, Object value) {
        if (value == null) {
            return;
        }
        if (value instanceof JsonNode node) {
            value = JSON.convertValue(node, Object.class);
        }
        if (value instanceof Iterable<?> items) {
            for (Object item : items) {
                query(pairs, name + "[]", item);
            }
        } else if (value instanceof Object[] items) {
            for (Object item : items) {
                query(pairs, name + "[]", item);
            }
        } else if (value instanceof Map<?, ?> map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) map).entrySet()) {
                query(pairs, name + "[" + e.getKey() + "]", e.getValue());
            }
        } else {
            pairs.add(encode(name) + "=" + encode(value.toString()));
        }
    }

    @Override
    public JsonNode call(String operation, Map<String, ?> input) {
        return call(operation, input, Map.of());
    }

    /** Calls an operation with extra headers, such as {@code Idempotency-Key} for {@code posts.save}. */
    public JsonNode call(String operation, Map<String, ?> input, Map<String, String> headers) {
        Built b = buildRequest(operation, input);
        Map<String, String> h = new LinkedHashMap<>(headers);
        if (b.body() != null) {
            h.put("Content-Type", "application/json");
        }
        return send(b.method(), baseUrl + "/api/v1" + b.path(), h, b.body() == null ? new byte[0] : b.body().getBytes(StandardCharsets.UTF_8));
    }

    /** Every item of a list that pages with {@code cursor} (posts.list, media.list), page after page. */
    public Iterable<JsonNode> pages(String operation, Map<String, ?> input) {
        return () -> new Iterator<>() {
            private final Map<String, Object> q = new LinkedHashMap<>(input == null ? Map.of() : input);
            private final int limit = q.get("limit") instanceof Number n ? n.intValue() : 100;
            private Iterator<JsonNode> page = null;
            private int size;
            private String last;
            private boolean done;

            {
                q.put("limit", limit);
            }

            @Override
            public boolean hasNext() {
                while (page == null || !page.hasNext()) {
                    if (done) {
                        return false;
                    }
                    if (last != null) {
                        q.put("cursor", last);
                    }
                    JsonNode p = call(operation, q);
                    size = p.size();
                    done = size < limit;
                    last = size > 0 ? p.get(size - 1).path("id").asText() : null;
                    page = p.iterator();
                }
                return true;
            }

            @Override
            public JsonNode next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                return page.next();
            }
        };
    }

    /** Adds a file to the media library; the answer's {@code id} goes into a post part's {@code mediaIds}. {@code clientId} may be null. */
    public JsonNode upload(byte[] content, String name, String contentType, String clientId) {
        String boundary = UUID.randomUUID().toString().replace("-", "");
        String safe = name.replace('"', '_').replace('\r', '_').replace('\n', '_');
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + safe + "\"\r\nContent-Type: "
                + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.writeBytes(content);
        out.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        // outside /api/v1: the one route that takes a file instead of JSON
        String query = clientId != null ? "?clientId=" + encode(clientId) : "";
        return send("POST", baseUrl + "/media/upload" + query, Map.of("Content-Type", "multipart/form-data; boundary=" + boundary), out.toByteArray());
    }

    private JsonNode send(String method, String url, Map<String, String> headers, byte[] body) {
        for (int attempt = 0;; attempt++) {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                    .method(method, body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Accept", "application/json")
                    .header("User-Agent", "indrava-java/" + VERSION);
            headers.forEach(rb::header);
            HttpResponse<String> res;
            try {
                res = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                throw new IndravaException(0, JSON.createObjectNode().put("message", "Request failed: " + e.getMessage()), null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IndravaException(0, JSON.createObjectNode().put("message", "Interrupted"), null);
            }
            JsonNode decoded = null;
            if (!res.body().isEmpty()) {
                try {
                    decoded = JSON.readTree(res.body());
                } catch (IOException e) {
                    decoded = JSON.createObjectNode().put("message", res.body().substring(0, Math.min(500, res.body().length())));
                }
            }
            int status = res.statusCode();
            if (status >= 200 && status < 300) {
                return decoded;
            }
            Double wait = null;
            if (status == 429) {
                try {
                    wait = res.headers().firstValue("Retry-After").map(Double::parseDouble).orElse(null);
                } catch (NumberFormatException ignored) {
                    // an HTTP-date Retry-After: fall back to one second
                }
                if (attempt < maxRetries) {
                    sleeper.accept(Duration.ofMillis((long) (Math.min(wait != null ? wait : 1.0, 60.0) * 1000)));
                    continue;
                }
            }
            throw new IndravaException(status, decoded, wait);
        }
    }
}
