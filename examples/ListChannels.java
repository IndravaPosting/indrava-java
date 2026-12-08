import com.fasterxml.jackson.databind.JsonNode;
import net.indrava.IndravaClient;

public class ListChannels {
    public static void main(String[] args) {
        IndravaClient client = IndravaClient.create(); // INDRAVA_API_KEY
        for (JsonNode channel : client.channels.list()) {
            System.out.println(channel.get("id").asText() + "  " + channel.get("name").asText());
        }
    }
}
