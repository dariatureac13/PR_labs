package broker.common;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/** One line per request and per delivery: time, event, client, topic, id, result. Thread-safe. */
public final class Log {
    private static PrintWriter file;

    private Log() {}

    public static synchronized void init(Path path) throws IOException {
        file = new PrintWriter(Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND), true);
    }

    public static synchronized void line(String event, String client, String topic, Object id, String result) {
        String s = Instant.now() + " " + event + " client=" + client + " topic=" + topic
                + " id=" + id + " result=" + result;
        System.out.println(s);
        if (file != null) file.println(s);
    }
}
