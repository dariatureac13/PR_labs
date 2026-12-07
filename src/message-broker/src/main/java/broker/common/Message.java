package broker.common;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** One message of a topic. Immutable, so it can be shared between threads safely. */
public record Message(long id, String topic, String sender, String body, Instant time) {

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("topic", topic);
        m.put("sender", sender);
        m.put("body", body);
        m.put("time", time.toString());
        return m;
    }

    public String toJson() { return Json.stringify(toMap()); }

    public static Message fromMap(Map<?, ?> m) {
        return new Message(
                ((Number) m.get("id")).longValue(),
                (String) m.get("topic"),
                (String) m.get("sender"),
                (String) m.get("body"),
                Instant.parse((String) m.get("time")));
    }
}
