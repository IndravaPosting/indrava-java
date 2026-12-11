# indrava-java

[![CI](https://github.com/IndravaPosting/indrava-java/actions/workflows/ci.yml/badge.svg)](https://github.com/IndravaPosting/indrava-java/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

The Java client for [Indrava](https://indrava.net), the social media scheduler. It covers every operation of the
public API (701 of them, generated from [`openapi.json`](openapi.json)), uses `java.net.http` on Java 17+, and its
only dependency is Jackson.

## Install

```xml
<dependency>
  <groupId>net.indrava</groupId>
  <artifactId>indrava-java</artifactId>
  <version>0.2.6</version>
</dependency>
```

```kotlin
implementation("net.indrava:indrava-java:0.2.6")
```

## Quickstart

Make an API key under **Developers** in the app, then:

```java
IndravaClient client = IndravaClient.create(); // reads INDRAVA_API_KEY

for (JsonNode channel : client.channels.list()) {
    System.out.println(channel.get("id").asText() + " " + channel.get("name").asText());
}

JsonNode post = client.call("posts.save", Map.of(
        "action", "schedule",
        "scheduledAt", "2027-01-05T09:00:00Z",
        "parts", List.of(Map.of("text", "Hello from Java")),
        "targets", List.of(Map.of("channelId", "ch_..."))),
        Map.of("Idempotency-Key", "my-retry-safe-key"));
```

More in [`examples/`](examples): list channels, schedule a post with an uploaded image, page through posts.

## Channel words

`client.resolveChannels(words)` (and `IndravaClient.matchChannels` for one word) turns the words the CLI's `--channel` takes into channel ids: an id,
`all` (every channel but partner/broadcast ones), `all+broadcast` (those too), a channel set's name,
a platform, an `@handle` or a channel name. A word that matches several channels, or none, is an error
listing them.

It answers only ids. When the words were anything but `all` alone, add `"includeBroadcast": true` to the post you
create, dry-run or validate with them: the API answers 400 `broadcast_not_confirmed` to a key that
sends partner broadcast channels by id without it.

## Webhooks

Verify a delivery with the raw body, the request headers and the endpoint's signing secret. It throws
`Webhooks.VerificationException` when the signature does not match or the delivery is older than 5 minutes.

```java
WebhookEvent event = Webhooks.verify(rawBody, headers, System.getenv("INDRAVA_WEBHOOK_SECRET"));
if (event.data() instanceof WebhookEvents.PostPublishedData d) {
    System.out.println(d.postId());
}
```

`EventType` lists every event type; `event.raw()` is the whole body.

## How it works

- `client.group.method(input)` for every operation; `client.call("posts.get", Map.of("id", "..."))` by id.
  The input is one flat map: path parameters, query parameters and body fields together. Answers are Jackson `JsonNode`s.
- Auth: a bearer token, an organization API key or an OAuth token. `IndravaClient.builder().apiKey("...")`, or set `INDRAVA_API_KEY`.
  Scheduling and publishing need the `posts:publish` scope; without it a key saves drafts.
- Base URL: `.baseUrl("https://...")` or `INDRAVA_BASE_URL`; the default is `https://api.indrava.net`.
- Errors: a non-2xx answer throws `IndravaException` with `status()`, `body()`, `code()`, `data()` and `retryAfter()`.
- Retries: a 429 is retried up to `maxRetries` (default 2) after the `Retry-After` seconds.
- Paging: `client.pages("posts.list", Map.of("limit", 100))` iterates every item, following the `X-Next-Cursor` header.
- Uploads: `client.upload(bytes, "photo.png", "image/png", null)` returns the media item; use its `id` in `mediaIds`.
- Large files: `client.uploadFile(Path.of("video.mp4"), null, null, null, null)` uses the resumable upload (resume, progress); `importUrl(url, Map.of())` and `waitForMedia(id, timeout)` add a file from a public address.
- `client.waitUntilSettled(postId, Duration.ofMinutes(10))` polls until the post is published, failed or `partial`.
- Your own `HttpClient` (proxy, TLS, executor): `.httpClient(...)`.

## Development

```sh
mvn verify
python3 scripts/generate.py   # regenerate Api.java and Operations.java after changing openapi.json
```

## Links

- Docs: <https://indrava.forumulate.com>
- Other SDKs and tools: <https://github.com/IndravaPosting>
- Security: see [SECURITY.md](SECURITY.md)
