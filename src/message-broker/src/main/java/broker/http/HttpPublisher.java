package broker.http;

import broker.common.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Publishes every line that the user types.  Usage: HttpPublisher <broker-url> <topic> <user> [token] */
public final class HttpPublisher {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: HttpPublisher <broker-url> <topic> <user> [token]   (or set BROKER_TOKEN)");
            System.exit(2);
        }
        String base = args[0].replaceAll("/+$", "");
        String topic = args[1];
        String user = args[2];
        String token = args.length > 3 ? args[3] : System.getenv("BROKER_TOKEN");

        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        URI uri = URI.create(base + "/topics/" + topic + "/messages");

        System.out.println("Publishing to [" + topic + "] as " + user + ". Type a line and press Enter (Ctrl+D to stop).");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) continue;
            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("sender", user);
            msg.put("body", line);
            HttpRequest.Builder rb = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(msg), StandardCharsets.UTF_8));
            if (token != null) rb.header("Authorization", "Bearer " + token);
            try {
                HttpResponse<String> r = http.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (r.statusCode() == 202) {
                    Map<?, ?> m = (Map<?, ?>) Json.parse(r.body());
                    System.out.println("  queued as #" + m.get("id") + " at " + m.get("time"));
                } else {
                    System.out.println("  rejected: " + r.statusCode() + " " + r.body());
                }
            } catch (IOException e) {
                System.out.println("  cannot reach the broker: " + e.getMessage());
            }
        }
    }
}
