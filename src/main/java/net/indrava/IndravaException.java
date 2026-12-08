package net.indrava;

import com.fasterxml.jackson.databind.JsonNode;

/** The API refused or failed. {@link #code()} is the API's own (FORBIDDEN, PLAN_LIMIT_REACHED, ...). */
public class IndravaException extends RuntimeException {
    private final int status;
    private final JsonNode body;
    private final Double retryAfter;

    public IndravaException(int status, JsonNode body, Double retryAfter) {
        super(body != null && body.path("message").isTextual() ? body.get("message").asText() : "The API answered " + status);
        this.status = status;
        this.body = body;
        this.retryAfter = retryAfter;
    }

    /** The HTTP status. */
    public int status() {
        return status;
    }

    /** The decoded error body, or null when empty. */
    public JsonNode body() {
        return body;
    }

    /** The API's error code, or null. */
    public String code() {
        return body != null && body.path("code").isTextual() ? body.get("code").asText() : null;
    }

    /** The API's extra detail of the error, or null. */
    public JsonNode data() {
        return body == null ? null : body.get("data");
    }

    /** Seconds to wait, on a 429 that said so; otherwise null. */
    public Double retryAfter() {
        return retryAfter;
    }
}
