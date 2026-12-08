import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.indrava.IndravaClient;

/** Usage: SchedulePost CHANNEL_ID IMAGE.png */
public class SchedulePost {
    public static void main(String[] args) throws Exception {
        IndravaClient client = IndravaClient.create();
        JsonNode media = client.upload(Files.readAllBytes(Path.of(args[1])), Path.of(args[1]).getFileName().toString(), "image/png", null);

        JsonNode post = client.call("posts.save", Map.of(
                "action", "schedule",
                "scheduledAt", Instant.now().plus(1, ChronoUnit.DAYS).toString(),
                "parts", List.of(Map.of("text", "Hello from the Java SDK", "mediaIds", List.of(media.get("id").asText()))),
                "targets", List.of(Map.of("channelId", args[0]))),
                Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        System.out.println("Created " + post.get("id").asText());
    }
}
