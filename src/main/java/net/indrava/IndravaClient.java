package net.indrava;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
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
    public static final String VERSION = "0.2.6";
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
                    Built b = buildRequest(operation, q);
                    HttpResponse<String> res = exchange(b.method(), baseUrl + "/api/v1" + b.path(), Map.of(), new byte[0]);
                    JsonNode p = decode(res);
                    size = p.size();
                    // the server says where the next page starts; an older one only fills the page
                    String next = res.headers().firstValue("X-Next-Cursor").orElse("");
                    done = next.isEmpty() && size < limit;
                    last = !next.isEmpty() ? next : size > 0 ? p.get(size - 1).path("id").asText() : null;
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

    /** Progress of {@link #uploadFile}: keep {@code uploadId} to resume. */
    public record UploadProgress(String uploadId, long sent, long size) {}

    /**
     * Adds a file of any size through the resumable upload, piece by piece (straight to the storage where the
     * server offers it), going on from where it stopped after a dropped connection. {@code name}, {@code clientId},
     * {@code resume} (the uploadId of an upload started earlier) and {@code onProgress} may be null.
     */
    public JsonNode uploadFile(Path path, String name, String clientId, String resume, Consumer<UploadProgress> onProgress) throws IOException {
        String base = baseUrl + "/media/uploads";
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
            long size = file.length();
            String id;
            long offset;
            int chunk;
            boolean direct;
            if (resume != null) {
                id = resume;
                offset = send("GET", base + "/" + id, Map.of(), new byte[0]).path("offset").asLong();
                chunk = 16 * 1024 * 1024;
                // a piece is 16 MB on every server so far; `direct` is found out by asking for a piece address
                int probe = exchange("GET", base + "/" + id + "/part?offset=" + offset, Map.of(), new byte[0]).statusCode();
                direct = probe >= 200 && probe < 300;
            } else {
                Map<String, Object> made = new LinkedHashMap<>();
                made.put("name", name != null ? name : path.getFileName().toString());
                made.put("size", size);
                if (clientId != null) {
                    made.put("clientId", clientId);
                }
                JsonNode m = send("POST", base, Map.of("Content-Type", "application/json"), JSON.writeValueAsBytes(made));
                id = m.path("id").asText();
                chunk = m.path("chunkBytes").asInt();
                direct = m.path("direct").asBoolean();
                offset = 0;
            }
            int failures = 0;
            while (offset < size) {
                byte[] piece = new byte[(int) Math.min(chunk, size - offset)];
                file.seek(offset);
                file.readFully(piece);
                try {
                    if (direct) {
                        String url = send("GET", base + "/" + id + "/part?offset=" + offset, Map.of(), new byte[0]).path("url").asText();
                        // a presigned address: our bearer must not go to the store
                        HttpResponse<Void> put;
                        try {
                            put = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(timeout).PUT(HttpRequest.BodyPublishers.ofByteArray(piece)).build(),
                                    HttpResponse.BodyHandlers.discarding());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted", e);
                        }
                        if (put.statusCode() < 200 || put.statusCode() >= 300) {
                            throw new IndravaException(put.statusCode(), JSON.createObjectNode().put("message", "The storage refused a piece"), null);
                        }
                        offset += piece.length;
                    } else {
                        HttpResponse<String> res = exchange("PATCH", base + "/" + id,
                                Map.of("Upload-Offset", Long.toString(offset), "Content-Type", "application/offset+octet-stream"), piece);
                        // 409: the server has more or less than we thought; it says how much
                        JsonNode body = res.statusCode() == 409 ? JSON.readTree(res.body()) : decode(res);
                        offset = body.path("offset").asLong(offset);
                    }
                    failures = 0;
                } catch (IOException | IndravaException e) {
                    boolean final_ = e instanceof IndravaException ie && ie.status() > 0 && ie.status() < 500 && ie.status() != 429;
                    if (final_ || ++failures > 5) {
                        throw e;
                    }
                    sleeper.accept(Duration.ofSeconds(1L << failures));
                    // where the server is now: a piece that arrived before the line dropped is not sent again
                    offset = send("GET", base + "/" + id, Map.of(), new byte[0]).path("offset").asLong();
                }
                if (onProgress != null) {
                    onProgress.accept(new UploadProgress(id, offset, size));
                }
            }
            return send("POST", base + "/" + id + "/complete", Map.of(), new byte[0]);
        }
    }

    /** Adds a file from a public address ({@code POST /media/import}); {@code options} may be empty. */
    public JsonNode importUrl(String url, Map<String, ?> options) {
        Map<String, Object> input = new LinkedHashMap<>(options);
        input.put("url", url);
        return call("media.importUrl", input);
    }

    /** The file once the library has it: waits while {@code GET /media/{id}} answers 404. */
    public JsonNode waitForMedia(String id, Duration timeout) {
        return waitFor("media " + id, () -> {
            try {
                return call("media.get", Map.of("id", id));
            } catch (IndravaException e) {
                if (e.status() == 404) {
                    return null;
                }
                throw e;
            }
        }, timeout);
    }

    /**
     * The post once every channel is done: published, failed, partly published, or a draft again after its
     * {@code mediaAsync} files failed. Polls {@code GET /posts/{id}} with a growing pause from 2 s to 30 s;
     * throws IllegalStateException when {@code timeout} passes first.
     */
    public JsonNode waitUntilSettled(String postId, Duration timeout) {
        return waitFor("post " + postId, () -> {
            JsonNode p = call("posts.get", Map.of("id", postId));
            String status = p.path("status").asText();
            boolean settled = List.of("published", "failed", "partial").contains(status)
                    || (status.equals("draft") && !p.path("draftProblem").isMissingNode() && !p.path("draftProblem").isNull());
            return settled ? p : null;
        }, timeout);
    }

    private static boolean same(JsonNode a, String b) {
        return a != null && a.isTextual() && !a.asText().isEmpty()
                && a.asText().replaceFirst("^@", "").equalsIgnoreCase(b.replaceFirst("^@", ""));
    }

    /**
     * Channel ids for one word as the CLI's {@code --channel} takes it: an id, {@code all} (every channel but
     * partner/broadcast ones), {@code all+broadcast} (those too), a channel set's
     * name (all its channels), or one channel by platform ({@code instagram}), {@code @handle} or name.
     *
     * @param channels the answer of {@code channels.list}
     * @param sets the answer of {@code channelSets.list}
     * @throws IllegalArgumentException when the word matches several channels (or none), listing them
     */
    public static List<String> matchChannels(String word, JsonNode channels, JsonNode sets) {
        List<JsonNode> all = new ArrayList<>();
        channels.forEach(all::add);
        // a broadcast channel fans out to partners: only "all+broadcast" or its own name sends there
        if (word.equals("all")) {
            return all.stream().filter(c -> !c.path("broadcast").asBoolean(false)).map(c -> c.path("id").asText()).toList();
        }
        if (word.equals("all+broadcast")) {
            return all.stream().map(c -> c.path("id").asText()).toList();
        }
        if (all.stream().anyMatch(c -> c.path("id").asText().equals(word))) {
            return List.of(word);
        }
        for (JsonNode x : sets) {
            if (same(x.get("name"), word)) {
                List<String> ids = new ArrayList<>();
                x.path("channelIds").forEach(i -> ids.add(i.asText()));
                return ids;
            }
        }
        List<JsonNode> found;
        if (word.startsWith("@")) {
            found = all.stream().filter(c -> same(c.get("handle"), word)).toList();
        } else {
            found = all.stream().filter(c -> c.path("provider").asText().equals(word)).toList();
            if (found.isEmpty()) {
                found = all.stream().filter(c -> same(c.get("name"), word) || same(c.get("handle"), word)).toList();
            }
        }
        if (found.size() == 1) {
            return List.of(found.get(0).path("id").asText());
        }
        if (found.isEmpty()) {
            throw new IllegalArgumentException("No channel matches \"" + word + "\"");
        }
        throw new IllegalArgumentException("\"" + word + "\" matches " + found.size() + " channels: " + String.join(", ",
                found.stream().map(c -> c.path("id").asText() + " (" + c.path("provider").asText() + " " + c.path("name").asText() + ")").toList()));
    }

    /**
     * Channel ids for words as {@link #matchChannels} takes them, without duplicates.
     * Only ids come back: when the words were anything but {@code all} alone, add
     * {@code "includeBroadcast": true} to the post, or the API answers 400 {@code broadcast_not_confirmed}
     * for a partner channel.
     */
    public List<String> resolveChannels(List<String> words) {
        JsonNode channels = call("channels.list", Map.of("status", "active"));
        JsonNode sets;
        try {
            sets = call("channelSets.list", Map.of());
        } catch (IndravaException e) {
            sets = JSON.createArrayNode();
        }
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        for (String w : words) {
            ids.addAll(matchChannels(w, channels, sets));
        }
        return List.copyOf(ids);
    }

    private JsonNode waitFor(String what, java.util.function.Supplier<JsonNode> poll, Duration timeout) {
        long until = System.nanoTime() + timeout.toNanos();
        for (Duration wait = Duration.ofSeconds(2);; wait = Duration.ofMillis(Math.min((long) (wait.toMillis() * 1.5), 30_000))) {
            JsonNode found = poll.get();
            if (found != null) {
                return found;
            }
            if (System.nanoTime() + wait.toNanos() > until) {
                throw new IllegalStateException("Timed out waiting for " + what);
            }
            sleeper.accept(wait);
        }
    }

    private JsonNode send(String method, String url, Map<String, String> headers, byte[] body) {
        return decode(exchange(method, url, headers, body));
    }

    /** Sends with the bearer, retrying a 429 after its Retry-After. */
    private HttpResponse<String> exchange(String method, String url, Map<String, String> headers, byte[] body) {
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
            if (res.statusCode() != 429 || attempt >= maxRetries) {
                return res;
            }
            Double wait = retryAfter(res);
            sleeper.accept(Duration.ofMillis((long) (Math.min(wait != null ? wait : 1.0, 60.0) * 1000)));
        }
    }

    private static Double retryAfter(HttpResponse<String> res) {
        try {
            return res.headers().firstValue("Retry-After").map(Double::parseDouble).orElse(null);
        } catch (NumberFormatException ignored) {
            return null; // an HTTP-date Retry-After: the caller falls back to one second
        }
    }

    private static JsonNode decode(HttpResponse<String> res) {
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
        throw new IndravaException(status, decoded, status == 429 ? retryAfter(res) : null);
    }
}
