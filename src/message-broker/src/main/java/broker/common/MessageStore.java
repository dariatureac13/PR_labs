package broker.common;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;

/**
 * Topics, their messages and ids, kept in memory and on disk (one file per topic).
 *
 * Thread-safety: the map of topics is concurrent; every topic is protected by its own lock,
 * so two publishers of the same topic never get the same id and never lose a message,
 * while publishers of different topics do not wait for each other.
 */
public final class MessageStore {

    public static final Pattern VALID_TOPIC = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    public record TopicInfo(String name, long size) {}

    private static final class Topic {
        final String name;
        final List<Message> messages = new ArrayList<>();
        long nextId = 1;
        Topic(String name) { this.name = name; }
    }

    private final Path dir;
    private final BlockingQueue<Message> delivery;
    private final ConcurrentMap<String, Topic> topics = new ConcurrentHashMap<>();

    public MessageStore(Path dir, BlockingQueue<Message> delivery) throws IOException {
        this.dir = dir;
        this.delivery = delivery;
        Files.createDirectories(dir);
        load();
    }

    /** Queues a new message: gives it the next id of its topic and the time, saves it, enqueues it. */
    public Message publish(String topicName, String sender, String body) throws IOException {
        Topic t = topics.computeIfAbsent(topicName, Topic::new);
        synchronized (t) {
            Message m = new Message(t.nextId, topicName, sender, body, Instant.now());
            t.messages.add(m);
            try {
                save(t);
            } catch (IOException | RuntimeException e) {
                t.messages.remove(t.messages.size() - 1); // not saved = not accepted, the id is not used
                throw e;
            }
            t.nextId++;
            delivery.add(m); // inside the lock: the queue gets the messages of a topic in id order
            return m;
        }
    }

    public List<TopicInfo> topics() {
        List<TopicInfo> out = new ArrayList<>();
        for (Topic t : topics.values()) {
            synchronized (t) { out.add(new TopicInfo(t.name, t.messages.size())); }
        }
        out.sort(Comparator.comparing(TopicInfo::name));
        return out;
    }

    // ------------------------------------------------------------- persistence

    private Path fileOf(String topic) { return dir.resolve(topic + ".json"); }

    /** Writes the whole topic to a temporary file, then puts it in the place of the old one. */
    private void save(Topic t) throws IOException {
        List<Object> list = new ArrayList<>();
        for (Message m : t.messages) list.add(m.toMap());
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("topic", t.name);
        doc.put("messages", list);
        byte[] bytes = Json.stringify(doc).getBytes(StandardCharsets.UTF_8);

        Path target = fileOf(t.name);
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
            out.write(bytes);
            out.getFD().sync(); // really on the disk before the move
        }
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void load() throws IOException {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                if (n.endsWith(".tmp")) { Files.delete(p); continue; } // a write that was killed: the old file is intact
                if (!n.endsWith(".json")) continue;
                try {
                    Map<?, ?> doc = (Map<?, ?>) Json.parse(Files.readString(p, StandardCharsets.UTF_8));
                    Topic t = new Topic((String) doc.get("topic"));
                    for (Object o : (List<?>) doc.get("messages")) {
                        Message m = Message.fromMap((Map<?, ?>) o);
                        t.messages.add(m);
                        t.nextId = m.id() + 1; // the ids go on
                    }
                    topics.put(t.name, t);
                } catch (RuntimeException e) {
                    throw new IOException("Corrupt data file " + p + ": " + e, e);
                }
            }
        }
    }
}
