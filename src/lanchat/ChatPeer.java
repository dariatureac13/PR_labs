package lanchat;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One peer of the LAN chat. There is no server: this object both sends and receives.
 *
 * It owns TWO UDP sockets:
 *   mcast - bound to 0.0.0.0:<chat port> with SO_REUSEADDR and joined to the multicast
 *           group. Carries the general channel and the presence traffic (join, hb, bye).
 *           Every peer on the computer shares this port, so all of them receive each
 *           multicast datagram.
 *   ucast - bound to 0.0.0.0:<ephemeral port>. Nobody else can bind this port, so a
 *           datagram sent to it reaches exactly this peer. Carries private messages,
 *           hello/deny replies and acknowledgements. Its port number is announced
 *           in join/hello/hb.
 */
final class ChatPeer {
    static final int MAX_DATAGRAM = 1400;     // bytes; safe below a 1500-byte Ethernet MTU
    static final long HEARTBEAT_MS = 5_000;   // "I am still here"
    static final long TIMEOUT_MS = 15_000;    // silent for this long -> considered gone
    static final long JOIN_WINDOW_MS = 1_000; // time to collect hello / deny replies
    static final int ACK_WAIT_MS = 600;       // wait for an ack before retransmitting
    static final int SEND_TRIES = 3;          // private message: 1 send + 2 retransmissions

    /** Thrown by start() when the peer could not join (for example, the name is taken). */
    static final class JoinFailed extends Exception {
        private static final long serialVersionUID = 1L;
        JoinFailed(String why) { super(why); }
    }

    private static final class Pending {
        final String targetId;
        final CountDownLatch acked = new CountDownLatch(1);
        Pending(String targetId) { this.targetId = targetId; }
    }

    private final String name;
    private final String id;
    private final int chatPort;
    private final InetAddress group;
    private final NetworkInterface iface;
    private final Crypto crypto;
    private final ChatLog log;
    private final Ui ui;
    private final long joinTs = System.currentTimeMillis();

    private MulticastSocket mcast;
    private DatagramSocket ucast;

    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicLong counter = new AtomicLong(1);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile boolean joined = false;
    private volatile String joinFailure = null;

    /** Remembers the last few thousand (type, sender, counter) triples to drop duplicates. */
    private final Map<String, Boolean> seen = Collections.synchronizedMap(
            new LinkedHashMap<String, Boolean>() {
                private static final long serialVersionUID = 1L;
                @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 4096; }
            });

    private final ScheduledExecutorService timers = Executors.newScheduledThreadPool(1, daemon("timers"));
    private final ExecutorService workers = Executors.newCachedThreadPool(daemon("worker"));

    ChatPeer(String name, int chatPort, InetAddress group, NetworkInterface iface,
             Crypto crypto, ChatLog log, Ui ui) {
        this.name = name;
        this.chatPort = chatPort;
        this.group = group;
        this.iface = iface;
        this.crypto = crypto;
        this.log = log;
        this.ui = ui;
        byte[] raw = new byte[8];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder();
        for (byte b : raw) sb.append(String.format("%02x", b));
        this.id = sb.toString();
    }

    String id() { return id; }
    int unicastPort() { return ucast.getLocalPort(); }

    private static java.util.concurrent.ThreadFactory daemon(String prefix) {
        return r -> {
            Thread t = new Thread(r, prefix);
            t.setDaemon(true);
            return t;
        };
    }

    // ================================================================ start / stop

    void start() throws IOException, InterruptedException, JoinFailed {
        // Task 1: bind to ALL addresses of the computer, sharing the port with other peers.
        mcast = new MulticastSocket(null);
        mcast.setReuseAddress(true);
        mcast.bind(new InetSocketAddress(chatPort));              // 0.0.0.0:chatPort
        mcast.setTimeToLive(1);                                   // never leave the local network
        mcast.setNetworkInterface(iface);
        mcast.joinGroup(new InetSocketAddress(group, chatPort), iface);

        // Task 3: a private socket that only this peer owns.
        ucast = new DatagramSocket(null);
        ucast.bind(new InetSocketAddress(0));                     // 0.0.0.0:<ephemeral>

        startReceiver(mcast, "rx-multicast");
        startReceiver(ucast, "rx-unicast");

        // Task 2: announce ourselves and collect the answers for one second.
        long t0 = System.currentTimeMillis();
        sendPresenceMulticast("join");
        boolean second = false;
        while (System.currentTimeMillis() - t0 < JOIN_WINDOW_MS && joinFailure == null) {
            if (!second && System.currentTimeMillis() - t0 >= 400) {
                sendPresenceMulticast("join"); // the first one may have been lost: UDP is unreliable
                second = true;
            }
            Thread.sleep(20);
        }
        if (joinFailure != null) {
            multicast("bye", Wire.bye(id, name));
            multicast("bye", Wire.bye(id, name));
            closeSockets();
            throw new JoinFailed(joinFailure);
        }
        joined = true;
        log.info("joined as " + name + " id=" + id + " unicast-port=" + ucast.getLocalPort());

        timers.scheduleAtFixedRate(() -> guard(() -> sendPresenceMulticast("hb")),
                HEARTBEAT_MS, HEARTBEAT_MS, TimeUnit.MILLISECONDS);
        timers.scheduleAtFixedRate(() -> guard(this::reap), 1000, 1000, TimeUnit.MILLISECONDS);
    }

    List<String> onlineNames() {
        List<String> names = new ArrayList<>();
        for (Peer p : peers.values()) names.add(p.name);
        Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    /** Idempotent: says goodbye, stops the threads and closes the sockets. */
    void shutdown() {
        if (!closed.compareAndSet(false, true)) return;
        if (joined) {
            multicast("bye", Wire.bye(id, name));
            multicast("bye", Wire.bye(id, name)); // sent twice: UDP may lose one
        }
        timers.shutdownNow();
        workers.shutdownNow();
        closeSockets();
        log.info("left the chat");
        log.close();
    }

    private void closeSockets() {
        if (mcast != null) {
            try { mcast.leaveGroup(new InetSocketAddress(group, chatPort), iface); } catch (IOException ignored) { }
            mcast.close();
        }
        if (ucast != null) ucast.close();
    }

    private void fatal(String message) {
        ui.println("* " + message);
        shutdown();
        System.exit(3);
    }

    private void guard(Runnable r) {
        try { r.run(); } catch (RuntimeException e) { log.info("timer task failed: " + e); }
    }

    // ================================================================ sending

    private void multicast(String kind, byte[] data) {
        SocketAddress dst = new InetSocketAddress(group, chatPort);
        try {
            mcast.send(new DatagramPacket(data, data.length, dst));
            log.send(dst, kind, data.length, "");
        } catch (IOException e) {
            log.send(dst, kind, data.length, "FAILED: " + e.getMessage());
        }
    }

    private void unicast(String kind, byte[] data, InetSocketAddress dst, String note) {
        try {
            ucast.send(new DatagramPacket(data, data.length, dst));
            log.send(dst, kind, data.length, note);
        } catch (IOException e) {
            log.send(dst, kind, data.length, "FAILED: " + e.getMessage());
        }
    }

    private void sendPresenceMulticast(String type) {
        multicast(type, Wire.presence(type, id, name, ucast.getLocalPort(), joinTs));
    }

    // ================================================================ user commands

    /** Returns an error text if the text cannot be sent, otherwise null. */
    private static String checkOutgoing(String text) {
        int n = text.codePointCount(0, text.length());
        if (n == 0) return "Empty message.";
        if (n > Wire.MAX_TEXT) return "Message too long: " + n + " characters (the limit is " + Wire.MAX_TEXT + ").";
        for (int i = 0; i < text.length(); i++)
            if (Character.isISOControl(text.charAt(i))) return "Control characters are not allowed in messages.";
        return null;
    }

    /** The general channel: ONE multicast datagram reaches every peer. */
    void sendGeneral(String text) {
        String err = checkOutgoing(text);
        if (err != null) { ui.println("* " + err); return; }
        byte[] data = Wire.msg(id, name, counter.getAndIncrement(), text);
        if (data.length > MAX_DATAGRAM) {
            ui.println("* Message does not fit in one datagram (" + data.length + " > " + MAX_DATAGRAM + " bytes). Shorten it.");
            return;
        }
        multicast("msg", data);
        // Our own copy comes back through the multicast loop; it is recognised by the sender id
        // and ignored, so the author sees the message exactly once: here.
        ui.println("[general] " + name + ": " + text);
    }

    /** A private message: encrypted, ONE unicast datagram to the receiver's private socket. */
    void sendPrivate(String target, String text) {
        String err = checkOutgoing(text);
        if (err != null) { ui.println("* " + err); return; }
        Peer p = findByName(target);
        if (p == null) { ui.println("* No user named '" + target + "' is online."); return; }
        long mid = counter.getAndIncrement();
        final byte[] data;
        try {
            Crypto.Sealed s = crypto.seal(text.getBytes(StandardCharsets.UTF_8), aad(id, name, mid, p.name));
            data = Wire.pm(id, name, mid, s.iv, s.ct);
        } catch (GeneralSecurityException e) {
            ui.println("* Encryption failed: " + e.getMessage());
            return;
        }
        if (data.length > MAX_DATAGRAM) {
            ui.println("* Message does not fit in one datagram (" + data.length + " > " + MAX_DATAGRAM + " bytes). Shorten it.");
            return;
        }
        ui.println("[private] " + name + " -> " + p.name + ": " + text);

        // UDP gives no delivery guarantee, so we rebuild a tiny part of what TCP does:
        // wait for an ack, retransmit up to SEND_TRIES times, then tell the user.
        Pending pend = new Pending(p.id);
        pending.put(mid, pend);
        workers.execute(() -> {
            try {
                for (int attempt = 1; attempt <= SEND_TRIES; attempt++) {
                    Peer cur = peers.get(p.id);
                    if (cur == null) {
                        ui.println("* Message to " + p.name + " was not delivered: the user left.");
                        return;
                    }
                    unicast("pm", data, new InetSocketAddress(cur.addr, cur.port), "try " + attempt);
                    if (pend.acked.await(ACK_WAIT_MS, TimeUnit.MILLISECONDS)) return;
                }
                ui.println("* Message to " + p.name + " was NOT confirmed after " + SEND_TRIES + " tries.");
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                pending.remove(mid);
            }
        });
    }

    void printUsers() {
        List<Peer> list = new ArrayList<>(peers.values());
        Collections.sort(list, (a, b) -> a.name.compareToIgnoreCase(b.name));
        ui.println("Online (" + (list.size() + 1) + "):");
        ui.println("  " + name + " (you)  port " + ucast.getLocalPort());
        long now = System.currentTimeMillis();
        for (Peer p : list)
            ui.println("  " + p.name + "  " + p.endpoint() + "  last heard " + (now - p.lastSeen) / 1000 + " s ago");
    }

    // ================================================================ receiving

    private void startReceiver(DatagramSocket sock, String threadName) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[65536]; // big enough to learn the real size of an oversized datagram
            while (!closed.get()) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    sock.receive(p);
                } catch (IOException e) {
                    if (closed.get() || sock.isClosed()) return;
                    try { Thread.sleep(50); } catch (InterruptedException ie) { return; }
                    continue;
                }
                try {
                    handle(p);
                } catch (RuntimeException e) { // a bug or a hostile datagram must never kill the chat
                    log.drop(p.getSocketAddress(), "?", p.getLength(), "internal error: " + e);
                }
            }
        }, threadName);
        t.setDaemon(true);
        t.start();
    }

    private void handle(DatagramPacket p) {
        SocketAddress src = p.getSocketAddress();
        InetSocketAddress from = (InetSocketAddress) src;
        int len = p.getLength();
        Wire.Msg m;
        try {
            if (len > MAX_DATAGRAM) throw new Wire.BadMessage("datagram too long (" + len + " > " + MAX_DATAGRAM + " bytes)");
            m = Wire.decode(p.getData(), p.getOffset(), len);
        } catch (Wire.BadMessage e) {
            log.drop(src, "?", len, e.getMessage());
            return;
        }
        if (m.id.equals(id)) {
            log.recv(src, m.t, len, "own echo, ignored");
            return;
        }
        switch (m.t) {
            case "join":
            case "hello":
            case "hb":   onPresence(m, from, len); break;
            case "bye":  onBye(m, from, len); break;
            case "deny": onDeny(m, from, len); break;
            case "msg":  onMsg(m, from, len); break;
            case "pm":   onPm(m, from, len); break;
            case "ack":  onAck(m, from, len); break;
            default:     log.drop(src, m.t, len, "unhandled type");
        }
    }

    private static boolean sameName(String a, String b) { return a.equalsIgnoreCase(b); }

    private static boolean less(long ts1, String id1, long ts2, String id2) {
        return ts1 != ts2 ? ts1 < ts2 : id1.compareTo(id2) < 0;
    }

    private Peer findByName(String n) {
        for (Peer p : peers.values()) if (sameName(p.name, n)) return p;
        return null;
    }

    private void onPresence(Wire.Msg m, InetSocketAddress from, int len) {
        InetSocketAddress reply = new InetSocketAddress(from.getAddress(), m.port);

        // 1. Somebody else uses MY name.
        if (sameName(m.name, name)) {
            boolean theyWin;
            if (m.t.equals("join")) theyWin = !joined && less(m.ts, m.id, joinTs, id);   // two simultaneous joins: earlier wins
            else theyWin = !joined || less(m.ts, m.id, joinTs, id);                      // an established peer already has it
            if (theyWin && !joined) {
                joinFailure = "The name '" + name + "' is already in use.";
                log.recv(from, m.t, len, "name clash: " + m.id + " has priority, we must give up");
            } else if (theyWin) {
                log.recv(from, m.t, len, "name clash after joining: " + m.id + " has priority");
                fatal("Another peer with the name '" + name + "' has priority. Leaving the chat.");
            } else if (m.t.equals("join")) {
                log.recv(from, m.t, len, "name clash: we have priority, sending deny");
                unicast("deny", Wire.deny(id, m.id, name), reply, "");
            } else {
                log.recv(from, m.t, len, "name clash: we have priority, ignored");
            }
            return;
        }

        // 2. Somebody else (not me) already uses this name.
        Peer clash = findByName(m.name);
        if (clash != null && !clash.id.equals(m.id)) {
            log.recv(from, m.t, len, "name '" + m.name + "' already used by " + clash.id);
            if (m.t.equals("join")) unicast("deny", Wire.deny(id, m.id, m.name), reply, "");
            return;
        }

        // 3. A normal peer: remember it.
        Peer fresh = new Peer(m.id, m.name, from.getAddress(), m.port, m.ts);
        Peer old = peers.putIfAbsent(m.id, fresh);
        boolean isNew = old == null;
        if (!isNew) old.refresh(from.getAddress(), m.port);
        log.recv(from, m.t, len, isNew ? "new peer " + m.name : "");
        if (isNew && (joined || !m.t.equals("hello"))) {
            ui.println("* " + m.name + " joined the chat");
            log.info(m.name + " joined (" + m.id + " at " + from.getAddress().getHostAddress() + ":" + m.port + ")");
        }
        if (m.t.equals("join")) {
            // Answer at once, directly to the newcomer's private socket, so that it learns who is online.
            unicast("hello", Wire.presence("hello", id, name, ucast.getLocalPort(), joinTs), reply, "");
        }
    }

    private void onDeny(Wire.Msg m, InetSocketAddress from, int len) {
        if (!m.to.equals(id)) { log.recv(from, "deny", len, "not for us, ignored"); return; }
        if (joined) { log.recv(from, "deny", len, "already joined, ignored"); return; }
        joinFailure = "The name '" + name + "' is already in use.";
        log.recv(from, "deny", len, "our join was refused");
    }

    private void onBye(Wire.Msg m, InetSocketAddress from, int len) {
        Peer p = peers.remove(m.id);
        if (p == null) { log.recv(from, "bye", len, "unknown peer, ignored"); return; }
        log.recv(from, "bye", len, p.name + " left");
        log.info(p.name + " left (goodbye)");
        ui.println("* " + p.name + " left the chat");
    }

    private void onMsg(Wire.Msg m, InetSocketAddress from, int len) {
        if (seen.put("msg:" + m.id + ":" + m.mid, Boolean.TRUE) != null) {
            log.recv(from, "msg", len, "duplicate, ignored");
            return;
        }
        Peer p = peers.get(m.id);
        if (p != null) p.lastSeen = System.currentTimeMillis();
        log.recv(from, "msg", len, "");
        ui.println("[general] " + m.name + ": " + m.text);
    }

    private void onPm(Wire.Msg m, InetSocketAddress from, int len) {
        final byte[] plain;
        try {
            plain = crypto.open(m.iv, m.ct, aad(m.id, m.name, m.mid, name));
        } catch (GeneralSecurityException e) {
            log.drop(from, "pm", len, "decryption failed (wrong key, modified, or not addressed to us)");
            return;
        }
        final String text;
        try {
            text = Wire.checkText(StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(plain)).toString());
        } catch (CharacterCodingException | Wire.BadMessage e) {
            log.drop(from, "pm", len, "decrypted text is invalid");
            return;
        }
        // Always acknowledge (the earlier ack may have been lost), but show the message only once.
        unicast("ack", Wire.ack(id, m.id, m.mid), from, "");
        if (seen.put("pm:" + m.id + ":" + m.mid, Boolean.TRUE) != null) {
            log.recv(from, "pm", len, "duplicate (retransmission), re-acked, not shown again");
            return;
        }
        Peer p = peers.get(m.id);
        if (p != null) p.lastSeen = System.currentTimeMillis();
        log.recv(from, "pm", len, "decrypted ok");
        ui.println("[private] " + m.name + ": " + text);
    }

    private void onAck(Wire.Msg m, InetSocketAddress from, int len) {
        Pending pend = m.to.equals(id) ? pending.get(m.mid) : null;
        if (pend == null || !pend.targetId.equals(m.id)) {
            log.recv(from, "ack", len, "unexpected ack, ignored");
            return;
        }
        log.recv(from, "ack", len, "delivered");
        pend.acked.countDown();
    }

    private void reap() {
        long now = System.currentTimeMillis();
        for (Peer p : peers.values()) {
            if (now - p.lastSeen > TIMEOUT_MS && peers.remove(p.id, p)) {
                log.info(p.name + " timed out (no datagram for " + (now - p.lastSeen) / 1000 + " s)");
                ui.println("* " + p.name + " left the chat (no heartbeat for " + TIMEOUT_MS / 1000 + " s)");
            }
        }
    }

    /**
     * Additional authenticated data of a private message. It is not secret, but it is covered by the
     * GCM tag: changing the sender, the counter, or redirecting the datagram to another receiver
     * makes decryption fail.
     */
    static byte[] aad(String senderId, String senderName, long mid, String recipientName) {
        return ("pm1|" + senderId + "|" + senderName + "|" + mid + "|" + recipientName.toLowerCase(Locale.ROOT))
                .getBytes(StandardCharsets.UTF_8);
    }
}
