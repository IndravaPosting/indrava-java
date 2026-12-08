import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import net.indrava.IndravaClient;

public class ListPosts {
    public static void main(String[] args) {
        IndravaClient client = IndravaClient.create();
        for (JsonNode post : client.pages("posts.list", Map.of("status", List.of("scheduled"), "limit", 50))) {
            System.out.println(post.get("id").asText() + "  " + post.get("status").asText());
        }
    }
}
