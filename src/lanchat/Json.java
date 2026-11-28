package lanchat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A tiny, strict JSON reader/writer (objects, arrays, strings, integers, doubles,
 * booleans, null). It is written by hand so that the project has no dependencies
 * and so that every byte that enters the chat is validated by code we can explain.
 *
 * Objects are read as LinkedHashMap, arrays as ArrayList, integers as Long.
 */
final class Json {
    private Json() {}

    private static final int MAX_DEPTH = 8;

    static final class JsonException extends Exception {
        private static final long serialVersionUID = 1L;
        JsonException(String message) { super(message); }
    }

    // ------------------------------------------------------------------ reading

    static Object parse(String text) throws JsonException {
        Parser p = new Parser(text);
        p.skipWs();
        Object value = p.readValue(0);
        p.skipWs();
        if (p.pos != text.length()) throw new JsonException("trailing characters after the JSON value");
        return value;
    }

    private static final class Parser {
        final String s;
        int pos = 0;

        Parser(String s) { this.s = s; }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        Object readValue(int depth) throws JsonException {
            if (depth > MAX_DEPTH) throw new JsonException("nesting too deep");
            if (pos >= s.length()) throw new JsonException("unexpected end of input");
            char c = s.charAt(pos);
            switch (c) {
                case '{': return readObject(depth);
                case '[': return readArray(depth);
                case '"': return readString();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) return readNumber();
                    throw new JsonException("unexpected character at position " + pos);
            }
        }

        void expect(String word) throws JsonException {
            if (!s.startsWith(word, pos)) throw new JsonException("invalid literal at position " + pos);
            pos += word.length();
        }

        Map<String, Object> readObject(int depth) throws JsonException {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // {
            skipWs();
            if (peek() == '}') { pos++; return map; }
            while (true) {
                skipWs();
                if (peek() != '"') throw new JsonException("object key expected at position " + pos);
                String key = readString();
                skipWs();
                if (peek() != ':') throw new JsonException("':' expected at position " + pos);
                pos++;
                skipWs();
                Object value = readValue(depth + 1);
                if (map.containsKey(key)) throw new JsonException("duplicate key '" + key + "'");
                map.put(key, value);
                skipWs();
                char c = peek();
                pos++;
                if (c == ',') continue;
                if (c == '}') return map;
                throw new JsonException("',' or '}' expected at position " + (pos - 1));
            }
        }

        List<Object> readArray(int depth) throws JsonException {
            List<Object> list = new ArrayList<>();
            pos++; // [
            skipWs();
            if (peek() == ']') { pos++; return list; }
            while (true) {
                skipWs();
                list.add(readValue(depth + 1));
                skipWs();
                char c = peek();
                pos++;
                if (c == ',') continue;
                if (c == ']') return list;
                throw new JsonException("',' or ']' expected at position " + (pos - 1));
            }
        }

        char peek() throws JsonException {
            if (pos >= s.length()) throw new JsonException("unexpected end of input");
            return s.charAt(pos);
        }

        String readString() throws JsonException {
            pos++; // opening quote
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (pos >= s.length()) throw new JsonException("unterminated string");
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c < 0x20) throw new JsonException("raw control character in string");
                if (c != '\\') { sb.append(c); continue; }
                if (pos >= s.length()) throw new JsonException("unterminated escape");
                char e = s.charAt(pos++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (pos + 4 > s.length()) throw new JsonException("short \\u escape");
                        int cp = 0;
                        for (int i = 0; i < 4; i++) {
                            int d = Character.digit(s.charAt(pos++), 16);
                            if (d < 0) throw new JsonException("bad \\u escape");
                            cp = cp * 16 + d;
                        }
                        sb.append((char) cp);
                        break;
                    default: throw new JsonException("unknown escape \\" + e);
                }
            }
        }

        Object readNumber() throws JsonException {
            int start = pos;
            if (peek() == '-') pos++;
            int digits = 0;
            while (pos < s.length() && Character.isDigit(s.charAt(pos)) && s.charAt(pos) < 128) { pos++; digits++; }
            if (digits == 0) throw new JsonException("digits expected at position " + pos);
            boolean isInt = true;
            if (pos < s.length() && s.charAt(pos) == '.') {
                isInt = false; pos++;
                int frac = 0;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') { pos++; frac++; }
                if (frac == 0) throw new JsonException("digits expected after '.'");
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isInt = false; pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                int exp = 0;
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') { pos++; exp++; }
                if (exp == 0) throw new JsonException("digits expected in exponent");
            }
            String token = s.substring(start, pos);
            try {
                if (isInt) {
                    if (token.length() > 18) throw new JsonException("integer too large");
                    return Long.parseLong(token);
                }
                return Double.parseDouble(token);
            } catch (NumberFormatException ex) {
                throw new JsonException("bad number");
            }
        }
    }

    // ------------------------------------------------------------------ writing

    static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void write(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String) {
            writeString(sb, (String) v);
        } else if (v instanceof Number || v instanceof Boolean) {
            sb.append(v);
        } else if (v instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : ((Map<String, Object>) v).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeString(sb, e.getKey());
                sb.append(':');
                write(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object o : (List<Object>) v) {
                if (!first) sb.append(',');
                first = false;
                write(sb, o);
            }
            sb.append(']');
        } else {
            throw new IllegalArgumentException("unsupported JSON type " + v.getClass());
        }
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c); // non-ASCII stays as raw UTF-8
            }
        }
        sb.append('"');
    }
}
