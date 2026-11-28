package lanchat;
import java.io.BufferedWriter;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * The log file: one line for every datagram sent, received or dropped.
 *   time  DIRECTION  endpoint  kind  size  [note]
 * DIRECTION is SEND (endpoint = destination), RECV or DROP (endpoint = source).
 * INFO lines record chat events (peer joined/left, name conflicts).
 */
final class ChatLog {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private final BufferedWriter out;

    ChatLog(String path) throws IOException {
        out = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(path, true), StandardCharsets.UTF_8));
    }

    static String ep(SocketAddress a) {
        if (a instanceof InetSocketAddress) {
            InetSocketAddress i = (InetSocketAddress) a;
            return (i.getAddress() == null ? i.getHostString() : i.getAddress().getHostAddress()) + ":" + i.getPort();
        }
        return String.valueOf(a);
    }

    private synchronized void line(String dir, String endpoint, String kind, int size, String note) {
        try {
            out.write(TIME.format(LocalDateTime.now()) + " " + String.format("%-4s", dir) + " " + endpoint
                    + " " + kind + " " + size + "B" + (note == null || note.isEmpty() ? "" : "  " + note));
            out.newLine();
            out.flush();
        } catch (IOException ignored) {
            // logging must never break the chat
        }
    }

    void send(SocketAddress to, String kind, int size, String note) { line("SEND", ep(to), kind, size, note); }
    void recv(SocketAddress from, String kind, int size, String note) { line("RECV", ep(from), kind, size, note); }
    void drop(SocketAddress from, String kind, int size, String why) { line("DROP", ep(from), kind, size, why); }

    synchronized void info(String text) {
        try {
            out.write(TIME.format(LocalDateTime.now()) + " INFO " + text);
            out.newLine();
            out.flush();
        } catch (IOException ignored) {
        }
    }

    synchronized void close() {
        try { out.close(); } catch (IOException ignored) { }
    }
}
