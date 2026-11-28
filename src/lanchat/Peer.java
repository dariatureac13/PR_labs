package lanchat;

import java.net.InetAddress;

/** What we know about another peer: who it is and where its private socket is. */
final class Peer {
    final String id;
    final String name;
    final long joinTs;
    volatile InetAddress addr;
    volatile int port;
    volatile long lastSeen;

    Peer(String id, String name, InetAddress addr, int port, long joinTs) {
        this.id = id;
        this.name = name;
        this.addr = addr;
        this.port = port;
        this.joinTs = joinTs;
        this.lastSeen = System.currentTimeMillis();
    }

    void refresh(InetAddress addr, int port) {
        this.addr = addr;
        this.port = port;
        this.lastSeen = System.currentTimeMillis();
    }

    String endpoint() {
        return addr.getHostAddress() + ":" + port;
    }
}
