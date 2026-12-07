package broker.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Tokens of the publishers: token -> (name, topics it may publish to). "*" means every topic. */
public final class TokenStore {

    public record Grant(String name, Set<String> topics) {
        public boolean allows(String topic) {
            return topics.contains("*") || topics.contains(topic);
        }
    }

    private final Map<String, Grant> grants;

    private TokenStore(Map<String, Grant> grants) { this.grants = grants; }

    public int size() { return grants.size(); }

    /** Returns the grant of the token, or null if the token is unknown. */
    public Grant find(String token) { return token == null ? null : grants.get(token); }

    public static TokenStore load(Path file) throws IOException {
        try {
            Map<?, ?> doc = (Map<?, ?>) Json.parse(Files.readString(file));
            Map<String, Grant> g = new HashMap<>();
            for (Object o : (List<?>) doc.get("tokens")) {
                Map<?, ?> e = (Map<?, ?>) o;
                String token = (String) e.get("token");
                String name = (String) e.get("name");
                if (token == null || token.isBlank() || name == null || name.isBlank())
                    throw new IllegalArgumentException("every token needs \"token\" and \"name\"");
                Set<String> topics = new HashSet<>();
                for (Object t : (List<?>) e.get("topics")) topics.add((String) t);
                g.put(token, new Grant(name, topics));
            }
            return new TokenStore(g);
        } catch (RuntimeException e) {
            throw new IOException("Bad tokens file " + file + ": " + e, e);
        }
    }
}
