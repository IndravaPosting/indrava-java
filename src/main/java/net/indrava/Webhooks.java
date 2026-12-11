package net.indrava;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Verifies webhook deliveries (Standard Webhooks signatures, sent by Indrava). */
public final class Webhooks {
    private Webhooks() {}

    private static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** The delivery is not authentic, too old or not an event. */
    public static final class VerificationException extends RuntimeException {
        public VerificationException(String message) {
            super(message);
        }
    }

    /** {@link #verify(String, Map, String, long, Instant)} with a 5-minute tolerance, checked against the current time. */
    public static WebhookEvent verify(String rawBody, Map<String, String> headers, String secret) {
        return verify(rawBody, headers, secret, 300, Instant.now());
    }

    /**
     * Checks the signature and age of a delivery and returns the parsed event.
     *
     * @param rawBody the request body exactly as received
     * @param headers the request headers (names in any case)
     * @param secret the endpoint's signing secret ({@code whsec_...})
     * @param toleranceSeconds how far the delivery's timestamp may be from {@code now}
     * @param now the time to check against
     */
    public static WebhookEvent verify(String rawBody, Map<String, String> headers, String secret, long toleranceSeconds, Instant now) {
        String id = null, ts = null, sigs = null;
        for (Map.Entry<String, String> h : headers.entrySet()) {
            switch (h.getKey().toLowerCase(java.util.Locale.ROOT)) {
                case "webhook-id" -> id = h.getValue();
                case "webhook-timestamp" -> ts = h.getValue();
                case "webhook-signature" -> sigs = h.getValue();
                default -> {}
            }
        }
        if (id == null || ts == null || sigs == null || !ts.matches("\\d{1,18}")) {
            throw new VerificationException("Missing or malformed webhook headers");
        }
        if (Math.abs(now.getEpochSecond() - Long.parseLong(ts)) > toleranceSeconds) {
            throw new VerificationException("Webhook timestamp is outside the tolerance");
        }
        byte[] expected;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(secret.startsWith("whsec_") ? secret.substring(6) : secret), "HmacSHA256"));
            expected = mac.doFinal((id + "." + ts + "." + rawBody).getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new VerificationException("The webhook secret is not valid base64");
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        for (String sig : sigs.split(" ")) {
            if (!sig.startsWith("v1,")) {
                continue;
            }
            byte[] given;
            try {
                given = Base64.getDecoder().decode(sig.substring(3));
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (MessageDigest.isEqual(expected, given)) {
                return parse(rawBody);
            }
        }
        throw new VerificationException("No webhook signature matches");
    }

    private static WebhookEvent parse(String rawBody) {
        try {
            JsonNode raw = JSON.readTree(rawBody);
            EventType type = EventType.from(raw.path("type").asText(null));
            WebhookEvents.Data data = type == null || !raw.hasNonNull("data") ? null : JSON.treeToValue(raw.get("data"), type.dataClass);
            return new WebhookEvent(raw.path("id").asText(null), type, raw.path("timestamp").asText(null),
                    raw.path("organization_id").asText(null), data, raw);
        } catch (java.io.IOException e) {
            throw new VerificationException("The webhook body is not a valid event: " + e.getMessage());
        }
    }
}
