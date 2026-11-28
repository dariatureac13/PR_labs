package lanchat;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The datagram format of the chat: one UTF-8 JSON object per datagram.
 *
 * Every datagram has "v" (version, always 1), "t" (type) and "id" (the random
 * 64-bit id of the sending peer, 16 hex digits). The other fields depend on the type
 * (see PROTOCOL.md). decode() is the single gate: anything that does not pass it is
 * dropped and logged by the caller.
 */
final class Wire {
    private Wire() {}

    static final int VERSION = 1;
    static final int MAX_TEXT = 500;

    static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,20}");
    static final Pattern ID = Pattern.compile("[0-9a-f]{16}");
    private static final Set<String> TYPES =
            Set.of("join", "hello", "hb", "bye", "deny", "msg", "pm", "ack");

    static final class BadMessage extends Exception {
        private static final long serialVersionUID = 1L;
        BadMessage(String why) { super(why); }
    }

    /** A validated datagram. Only the fields of its type are filled in. */
    static final class Msg {
        String t;          // type
        String id;         // sender's peer id
        String name;       // sender's name
        String to;         // peer id of the addressee (deny, ack)
        int port;          // sender's private (unicast) port (join, hello, hb)
        long ts;           // time the sender joined, ms since epoch (join, hello, hb)
        long mid;          // message counter of the sender (msg, pm, ack)
        String text;       // general message text
        byte[] iv, ct;     // private message: GCM nonce and ciphertext+tag
    }

    // ------------------------------------------------------------------ decoding

    static Msg decode(byte[] buf, int off, int len) throws BadMessage {
        String s;
        try {
            s = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(buf, off, len)).toString();
        } catch (CharacterCodingException e) {
            throw new BadMessage("not valid UTF-8");
        }
        Object root;
        try {
            root = Json.parse(s);
        } catch (Json.JsonException e) {
            throw new BadMessage("not valid JSON (" + e.getMessage() + ")");
        }
        if (!(root instanceof Map)) throw new BadMessage("JSON value is not an object");
        @SuppressWarnings("unchecked")
        Map<String, Object> o = (Map<String, Object>) root;

        if (lng(o, "v", 0, 1000) != VERSION) throw new BadMessage("unsupported version");
        Msg m = new Msg();
        m.t = str(o, "t", 8);
        if (!TYPES.contains(m.t)) throw new BadMessage("unknown type '" + abbreviate(m.t) + "'");
        m.id = id(o, "id");

        switch (m.t) {
            case "join":
            case "hello":
            case "hb":
                m.name = name(o);
                m.port = (int) lng(o, "port", 1, 65535);
                m.ts = lng(o, "ts", 1, Long.MAX_VALUE / 2);
                break;
            case "bye":
                m.name = name(o);
                break;
            case "deny":
                m.to = id(o, "to");
                m.name = name(o);
                break;
            case "msg":
                m.name = name(o);
                m.mid = lng(o, "mid", 0, 1L << 53);
                m.text = checkText(str(o, "text", 4 * MAX_TEXT));
                break;
            case "pm":
                m.name = name(o);
                m.mid = lng(o, "mid", 0, 1L << 53);
                m.iv = b64(o, "iv", 12, 12);
                m.ct = b64(o, "ct", 16 + 1, 2200);
                break;
            case "ack":
                m.to = id(o, "to");
                m.mid = lng(o, "mid", 0, 1L << 53);
                break;
            default:
                throw new BadMessage("unhandled type");
        }
        return m;
    }

    /** Text rules shared by the general channel and (decrypted) private messages. */
    static String checkText(String text) throws BadMessage {
        int n = text.codePointCount(0, text.length());
        if (n < 1) throw new BadMessage("empty text");
        if (n > MAX_TEXT) throw new BadMessage("text longer than " + MAX_TEXT + " characters");
        for (int i = 0; i < text.length(); i++) {
            if (Character.isISOControl(text.charAt(i)))
                throw new BadMessage("control character in text");
        }
        return text;
    }

    private static Object field(Map<String, Object> o, String key) throws BadMessage {
        if (!o.containsKey(key)) throw new BadMessage("missing field '" + key + "'");
        return o.get(key);
    }

    private static String str(Map<String, Object> o, String key, int maxLen) throws BadMessage {
        Object v = field(o, key);
        if (!(v instanceof String)) throw new BadMessage("field '" + key + "' is not a string");
        String s = (String) v;
        if (s.length() > maxLen) throw new BadMessage("field '" + key + "' too long");
        return s;
    }

    private static long lng(Map<String, Object> o, String key, long min, long max) throws BadMessage {
        Object v = field(o, key);
        if (!(v instanceof Long)) throw new BadMessage("field '" + key + "' is not an integer");
        long n = (Long) v;
        if (n < min || n > max) throw new BadMessage("field '" + key + "' out of range");
        return n;
    }

    private static String id(Map<String, Object> o, String key) throws BadMessage {
        String s = str(o, key, 16);
        if (!ID.matcher(s).matches()) throw new BadMessage("field '" + key + "' is not a peer id");
        return s;
    }

    private static String name(Map<String, Object> o) throws BadMessage {
        String s = str(o, "name", 64);
        if (!NAME.matcher(s).matches()) throw new BadMessage("invalid user name");
        return s;
    }

    private static byte[] b64(Map<String, Object> o, String key, int minBytes, int maxBytes) throws BadMessage {
        String s = str(o, key, 4 * maxBytes / 3 + 8);
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            throw new BadMessage("field '" + key + "' is not base64");
        }
        if (raw.length < minBytes || raw.length > maxBytes) throw new BadMessage("field '" + key + "' has a wrong size");
        return raw;
    }

    private static String abbreviate(String s) {
        return s.length() <= 12 ? s : s.substring(0, 12) + "...";
    }

    // ------------------------------------------------------------------ encoding

    private static byte[] bytes(Map<String, Object> o) {
        return Json.write(o).getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, Object> base(String type, String id) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("v", (long) VERSION);
        o.put("t", type);
        o.put("id", id);
        return o;
    }

    /** join, hello and hb carry the same fields: who I am, where my private socket is, when I joined. */
    static byte[] presence(String type, String id, String name, int port, long ts) {
        Map<String, Object> o = base(type, id);
        o.put("name", name);
        o.put("port", (long) port);
        o.put("ts", ts);
        return bytes(o);
    }

    static byte[] bye(String id, String name) {
        Map<String, Object> o = base("bye", id);
        o.put("name", name);
        return bytes(o);
    }

    static byte[] deny(String id, String to, String name) {
        Map<String, Object> o = base("deny", id);
        o.put("to", to);
        o.put("name", name);
        return bytes(o);
    }

    static byte[] msg(String id, String name, long mid, String text) {
        Map<String, Object> o = base("msg", id);
        o.put("name", name);
        o.put("mid", mid);
        o.put("text", text);
        return bytes(o);
    }

    static byte[] pm(String id, String name, long mid, byte[] iv, byte[] ct) {
        Map<String, Object> o = base("pm", id);
        o.put("name", name);
        o.put("mid", mid);
        o.put("iv", Base64.getEncoder().encodeToString(iv));
        o.put("ct", Base64.getEncoder().encodeToString(ct));
        return bytes(o);
    }

    static byte[] ack(String id, String to, long mid) {
        Map<String, Object> o = base("ack", id);
        o.put("to", to);
        o.put("mid", mid);
        return bytes(o);
    }
}
