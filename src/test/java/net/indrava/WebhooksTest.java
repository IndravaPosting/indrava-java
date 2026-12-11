package net.indrava;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WebhooksTest {
    static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    static final String BODY = "{\"test\": 2432232314}";
    static final String SIG = "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=";
    static final Instant NOW = Instant.ofEpochSecond(1614265330);

    static Map<String, String> headers(String sig) {
        return Map.of("Webhook-Id", "msg_p5jXN8AQM9LWM0D4loKWxJek", "webhook-timestamp", "1614265330", "webhook-signature", sig);
    }

    @Test
    void valid() {
        WebhookEvent e = Webhooks.verify(BODY, headers(SIG), SECRET, 300, NOW);
        assertEquals(2432232314L, e.raw().get("test").asLong());
        assertNull(e.type());
    }

    @Test
    void secondSignatureInList() {
        Webhooks.verify(BODY, headers("v1,AAAA " + SIG), SECRET, 300, NOW);
    }

    @Test
    void wrongBody() {
        assertThrows(Webhooks.VerificationException.class, () -> Webhooks.verify("{\"test\": 2432232315}", headers(SIG), SECRET, 300, NOW));
    }

    @Test
    void stale() {
        assertThrows(Webhooks.VerificationException.class, () -> Webhooks.verify(BODY, headers(SIG), SECRET, 300, NOW.plusSeconds(301)));
    }

    @Test
    void missingHeader() {
        assertThrows(Webhooks.VerificationException.class,
                () -> Webhooks.verify(BODY, Map.of("webhook-id", "msg_p5jXN8AQM9LWM0D4loKWxJek", "webhook-timestamp", "1614265330"), SECRET, 300, NOW));
    }

    @Test
    void typedEvent() throws Exception {
        String body = "{\"id\":\"evt_1\",\"type\":\"target.published\",\"timestamp\":\"2026-12-11T00:00:00Z\",\"organization_id\":\"org_1\","
                + "\"data\":{\"postId\":\"p\",\"targetId\":\"t\",\"channelId\":\"c\",\"warnings\":[{\"code\":\"x\",\"message\":\"m\",\"partIndex\":0}],\"extra\":1}}";
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Base64.getDecoder().decode(SECRET.substring(6)), "HmacSHA256"));
        String sig = "v1," + Base64.getEncoder().encodeToString(mac.doFinal(("msg_p5jXN8AQM9LWM0D4loKWxJek.1614265330." + body).getBytes(StandardCharsets.UTF_8)));
        WebhookEvent e = Webhooks.verify(body, headers(sig), SECRET, 300, NOW);
        assertEquals(EventType.TARGET_PUBLISHED, e.type());
        assertEquals("org_1", e.organizationId());
        WebhookEvents.TargetPublishedData d = assertInstanceOf(WebhookEvents.TargetPublishedData.class, e.data());
        assertEquals("p", d.postId());
        assertEquals("x", d.warnings().get(0).code());
        assertEquals(44, EventType.values().length);
    }
}
