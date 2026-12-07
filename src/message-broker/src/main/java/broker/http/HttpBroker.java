package broker.http;

import broker.common.Hub;
import broker.common.Json;
import broker.common.Log;
import broker.common.Message;
import broker.common.MessageStore;
import broker.common.TokenStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Part 1: the message broker over HTTP, on the HttpServer of the standard library.
 *
 *   POST /topics/{topic}/messages   queues a message              -> 202 Accepted
 *   GET  /topics/{topic}/stream     new messages, as they arrive  -> 200 OK (the answer stays open)
 *   GET  /topics                    the topics and their sizes    -> 200 OK
 */
public final class HttpBroker {
    private static final int MAX_BODY = 1 << 20; // 1 MiB

    /** An error that the client must see: becomes the status code of the answer. */
    private static final class HttpError extends RuntimeException {
        final int status;
        HttpError(int status, String message) { super(message); this.status = status; }
    }

    private final MessageStore store;
    private final Hub hub;
    private final TokenStore tokens; // null = anybody may publish

    private HttpBroker(MessageStore store, Hub hub, TokenStore tokens) {
        this.store = store;
        this.hub = hub;
        this.tokens = tokens;
    }

    public static void main(String[] args) throws Exception {
        int port = 8080;
        Path data = Path.of("data");
        Path tokenFile = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--data" -> data = Path.of(args[++i]);
                case "--tokens" -> tokenFile = Path.of(args[++i]);
                default -> {
                    System.err.println("Usage: HttpBroker [--port 8080] [--data data] [--tokens tokens.json]");
                    System.exit(2);
                }
            }
        }
        Log.init(Path.of("broker.log"));
        Hub hub = new Hub();
        MessageStore store = new MessageStore(data, hub.incoming());
        TokenStore tokens = tokenFile == null ? null : TokenStore.load(tokenFile);
        hub.startDelivery();

        HttpBroker broker = new HttpBroker(store, hub, tokens);
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", broker::handle);
        server.setExecutor(Executors.newCachedThreadPool()); // requests are handled concurrently
        server.start();
        System.out.println("HTTP broker on port " + port + ", data in " + data.toAbsolutePath()
                + ", publishing " + (tokens == null ? "open to everybody"
                : "needs a token (" + tokens.size() + " tokens)"));
    }

    // ------------------------------------------------------------------ routing

    private void handle(HttpExchange ex) {
        String client = ex.getRemoteAddress().getAddress().getHostAddress() + ":" + ex.getRemoteAddress().getPort();
        String topic = "-";
        try {
            String path = ex.getRequestURI().getPath();
            String[] p = path.split("/"); // "/topics/grades/stream" -> "", "topics", "grades", "stream"
            if (path.equals("/topics") || path.equals("/topics/")) {
                requireMethod(ex, "GET");
                sendJson(ex, 200, topicList());
                Log.line("LIST", client, "-", "-", "200");
            } else if (p.length == 4 && p[1].equals("topics") && p[3].equals("messages")) {
                topic = checkTopic(p[2]);
                requireMethod(ex, "POST");
                publish(ex, client, topic);
            } else if (p.length == 4 && p[1].equals("topics") && p[3].equals("stream")) {
                topic = checkTopic(p[2]);
                requireMethod(ex, "GET");
                stream(ex, client, topic);
            } else {
                throw new HttpError(404, "no such path: " + path);
            }
        } catch (HttpError e) {
            Log.line("REQUEST", client, topic, "-", e.status + " " + e.getMessage());
            fail(ex, e.status, e.getMessage());
        } catch (Throwable t) { // the broker never crashes because of a request
            Log.line("REQUEST", client, topic, "-", "500 " + t);
            fail(ex, 500, "internal error");
        }
    }

    private static String checkTopic(String topic) {
        if (!MessageStore.VALID_TOPIC.matcher(topic).matches())
            throw new HttpError(400, "invalid topic name (letters, digits, - and _, up to 64)");
        return topic;
    }

    private static void requireMethod(HttpExchange ex, String method) {
        if (!ex.getRequestMethod().equals(method)) {
            ex.getResponseHeaders().set("Allow", method);
            throw new HttpError(405, "use " + method + " here");
        }
    }

    // ------------------------------------------------------------------ publish

    private void publish(HttpExchange ex, String client, String topic) throws IOException {
        String sender = null;
        if (tokens != null) { // Task 3: Authorization: Bearer <token>
            String h = ex.getRequestHeaders().getFirst("Authorization");
            TokenStore.Grant g = null;
            if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7)) g = tokens.find(h.substring(7).trim());
            if (g == null) throw new HttpError(401, "missing or unknown token");
            if (!g.allows(topic)) throw new HttpError(403, g.name() + " may not publish to " + topic);
            sender = g.name(); // the name comes from the token, so nobody can sign as somebody else
        }

        byte[] raw = ex.getRequestBody().readNBytes(MAX_BODY + 1);
        if (raw.length > MAX_BODY) throw new HttpError(413, "request body too large");
        Object json;
        try {
            json = Json.parse(new String(raw, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new HttpError(400, e.getMessage());
        }
        if (!(json instanceof Map<?, ?> obj)) throw new HttpError(400, "the body must be a JSON object");
        if (!(obj.get("body") instanceof String text) || text.isBlank())
            throw new HttpError(400, "field \"body\" must be a non-empty string");
        if (sender == null) {
            if (!(obj.get("sender") instanceof String s) || s.isBlank() || s.length() > 100)
                throw new HttpError(400, "field \"sender\" must be a non-empty string (up to 100 characters)");
            sender = s;
        }

        Message m = store.publish(topic, sender, text);  // id + time + disk + queue
        sendJson(ex, 202, m.toMap());                    // at once: nobody waits for the subscribers
        Log.line("PUBLISH", client, topic, m.id(), "202 from " + sender);
    }

    // ------------------------------------------------------------------- stream

    /**
     * The answer that stays open: status 200 with no length (chunked), then one JSON message
     * per line, for as long as the subscriber is connected. An empty line every 15 s is a
     * keep-alive that also tells us when the subscriber is gone.
     */
    private void stream(HttpExchange ex, String client, String topic) {
        Hub.Subscription sub = hub.subscribe(client, topic);
        try {
            ex.getResponseHeaders().set("Content-Type", "application/x-ndjson; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, 0); // 0 = unknown length: the answer stays open
            OutputStream out = ex.getResponseBody();
            Log.line("SUBSCRIBE", client, topic, "-", "200 stream opened");
            out.write('\n');
            out.flush();
            while (!sub.isClosed()) {
                Message m = sub.poll(15, TimeUnit.SECONDS);
                if (m == null) { out.write('\n'); out.flush(); continue; }
                try {
                    out.write((m.toJson() + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException e) {
                    Log.line("DELIVER", client, topic, m.id(), "FAILED " + e.getMessage());
                    throw e;
                }
                Log.line("DELIVER", client, topic, m.id(), "OK");
            }
            Log.line("SUBSCRIBE", client, topic, "-", "closed by the broker (too slow)");
        } catch (IOException e) {
            Log.line("SUBSCRIBE", client, topic, "-", "subscriber gone, forgotten");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            hub.unsubscribe(sub);
            ex.close();
        }
    }

    // ------------------------------------------------------------------ helpers

    private Object topicList() {
        List<Object> list = new ArrayList<>();
        for (MessageStore.TopicInfo t : store.topics()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topic", t.name());
            m.put("size", t.size());
            list.add(m);
        }
        return list;
    }

    private static void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
    }

    private static void fail(HttpExchange ex, int status, String message) {
        try {
            if (status == 401) ex.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("error", message);
            sendJson(ex, status, m);
        } catch (Throwable ignored) {
            // the client is gone or the answer was already started: nothing more to do
        } finally {
            ex.close();
        }
    }
}
