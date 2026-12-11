package net.indrava;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One webhook delivery. {@code type} is null and {@code data} is null for an event type this version does not know;
 * {@code raw} is always the whole body.
 */
public record WebhookEvent(String id, EventType type, String timestamp, String organizationId, WebhookEvents.Data data, JsonNode raw) {}
