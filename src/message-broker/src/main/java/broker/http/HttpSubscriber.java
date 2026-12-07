package broker.http;

import broker.common.Json;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Stream;

/** Shows each message of a topic as it arrives.  Usage: HttpSubscriber <broker-url> <topic> */
public final class HttpSubscriber {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: HttpSubscriber <broker-url> <topic>");
            System.exit(2);
        }
        String base = args[0].replaceAll("/+$", "");
        String topic = args[1];

        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/topics/" + topic + "/stream")).GET().build();

        System.out.println("Subscribed to [" + topic + "] on " + base + " (Ctrl+C to stop)");
        while (true) { // if the broker stops or restarts, subscribe again
            try {
                HttpResponse<Stream<String>> resp = http.send(req, HttpResponse.BodyHandlers.ofLines());
                if (resp.statusCode() != 200) {
                    System.out.println("(the broker answered " + resp.statusCode() + ")");
                    resp.body().close();
                } else {
                    try (Stream<String> lines = resp.body()) {
                        lines.forEach(HttpSubscriber::show); // blocks: the answer stays open
                    }
                    System.out.println("(the broker closed the stream)");
                }
            } catch (IOException | RuntimeException e) {
                System.out.println("(broker unreachable: " + e.getMessage() + ")");
            }
            System.out.println("(trying again in 2 s)");
            Thread.sleep(2000);
        }
    }

    private static void show(String line) {
        if (line.isBlank()) return; // keep-alive
        Map<?, ?> m = (Map<?, ?>) Json.parse(line);
        System.out.println("[" + m.get("topic") + "] " + m.get("sender") + ": " + m.get("body"));
    }
}
