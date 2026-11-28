package lanchat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.BindException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * LAN chat, laboratory work 3.
 *
 *   java -jar lanchat.jar <name> <port> <passphrase> [--iface eth0] [--group 239.255.42.99] [--log file]
 */
public final class Main {
    private static final String DEFAULT_GROUP = "239.255.42.99";

    public static void main(String[] args) throws Exception {
        // The multicast API behaves best on the IPv4 stack.
        System.setProperty("java.net.preferIPv4Stack", "true");

        List<String> positional = new ArrayList<>();
        String ifaceName = null;
        String groupText = DEFAULT_GROUP;
        String logPath = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--iface": ifaceName = value(args, ++i, a); break;
                case "--group": groupText = value(args, ++i, a); break;
                case "--log": logPath = value(args, ++i, a); break;
                case "--list-ifaces": listInterfaces(); return;
                case "-h":
                case "--help": usage(); return;
                default:
                    if (a.startsWith("--")) die("Unknown option " + a);
                    positional.add(a);
            }
        }
        if (positional.size() != 3) { usage(); System.exit(1); }

        String name = positional.get(0);
        if (!Wire.NAME.matcher(name).matches())
            die("The name must be 1-20 characters: letters, digits, '_' or '-'.");
        int port = 0;
        try { port = Integer.parseInt(positional.get(1)); } catch (NumberFormatException ignored) { }
        if (port < 1024 || port > 65535) die("The port must be a number between 1024 and 65535.");
        String passphrase = positional.get(2);
        if (passphrase.isEmpty()) die("The passphrase must not be empty.");

        InetAddress group = InetAddress.getByName(groupText);
        if (!group.isMulticastAddress()) die(groupText + " is not a multicast address (224.0.0.0 - 239.255.255.255).");
        NetworkInterface iface = chooseInterface(ifaceName);
        if (logPath == null) logPath = "chat-" + name + "-" + port + ".log";

        Ui ui = new Ui();
        ChatLog log = new ChatLog(logPath);
        Crypto crypto = new Crypto(passphrase, port); // PBKDF2: takes a fraction of a second

        ChatPeer peer = new ChatPeer(name, port, group, iface, crypto, log, ui);
        Runtime.getRuntime().addShutdownHook(new Thread(peer::shutdown)); // Ctrl+C also says goodbye

        try {
            peer.start();
        } catch (ChatPeer.JoinFailed e) {
            ui.println("* " + e.getMessage() + " You did not join the chat.");
            log.close();
            System.exit(2);
        } catch (BindException e) {
            die("Cannot bind port " + port + ": " + e.getMessage());
        }

        ui.println("LAN chat: you are " + name + " (peer " + peer.id() + ")");
        ui.println("  chat port " + port + ", private port " + peer.unicastPort() + ", group " + groupText
                + " on " + iface.getName() + ", log " + logPath);
        List<String> online = peer.onlineNames();
        ui.println("* You joined the chat. " + (online.isEmpty() ? "Nobody else is online." : "Online: " + String.join(", ", online)));
        ui.println("Commands: text | /msg name text | /users | /quit");

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            line = line.strip();
            if (line.isEmpty()) continue;
            if (!line.startsWith("/")) {
                peer.sendGeneral(line);
                continue;
            }
            String[] parts = line.split("\\s+", 3);
            switch (parts[0]) {
                case "/quit":
                    peer.shutdown();
                    return;
                case "/users":
                    peer.printUsers();
                    break;
                case "/msg":
                    if (parts.length < 3) ui.println("* Usage: /msg name text");
                    else peer.sendPrivate(parts[1], parts[2]);
                    break;
                default:
                    ui.println("* Unknown command " + parts[0] + ". Commands: /msg name text, /users, /quit");
            }
        }
        peer.shutdown(); // end of input behaves like /quit
    }

    // ------------------------------------------------------------------ helpers

    private static String value(String[] args, int i, String option) {
        if (i >= args.length) die("Option " + option + " needs a value.");
        return args[i];
    }

    private static void die(String message) {
        System.err.println("Error: " + message);
        System.exit(1);
    }

    private static void usage() {
        System.out.println("Usage: java -jar lanchat.jar <name> <port> <passphrase> [options]");
        System.out.println("  <name>        your user name (letters, digits, _ -; max 20)");
        System.out.println("  <port>        the port of the chat (1024-65535); all peers of one chat use the same one");
        System.out.println("  <passphrase>  secret shared by the chat; private messages are encrypted with a key derived from it");
        System.out.println("Options:");
        System.out.println("  --iface NAME   network interface for multicast (default: picked automatically)");
        System.out.println("  --group ADDR   multicast group (default " + DEFAULT_GROUP + ")");
        System.out.println("  --log FILE     log file (default chat-<name>-<port>.log)");
        System.out.println("  --list-ifaces  show the usable interfaces and exit");
    }

    private static Inet4Address firstIPv4(NetworkInterface ni) {
        for (InterfaceAddress ia : ni.getInterfaceAddresses())
            if (ia.getAddress() instanceof Inet4Address) return (Inet4Address) ia.getAddress();
        return null;
    }

    private static boolean looksVirtual(NetworkInterface ni) {
        String n = ni.getName().toLowerCase();
        return ni.isVirtual() || n.startsWith("docker") || n.startsWith("br-") || n.startsWith("veth")
                || n.startsWith("virbr") || n.startsWith("vmnet") || n.startsWith("vboxnet");
    }

    private static void listInterfaces() throws SocketException {
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            Inet4Address a = firstIPv4(ni);
            if (a != null && ni.isUp())
                System.out.println(ni.getName() + "  " + a.getHostAddress() + (ni.supportsMulticast() ? "" : "  (no multicast)"));
        }
    }

    /** Picks the interface for multicast: a real, up, multicast-capable one with an IPv4 address (LAN first). */
    private static NetworkInterface chooseInterface(String wanted) throws SocketException {
        if (wanted != null) {
            NetworkInterface ni = NetworkInterface.getByName(wanted);
            if (ni == null || firstIPv4(ni) == null) die("No usable interface named '" + wanted + "'. Try --list-ifaces.");
            return ni;
        }
        NetworkInterface best = null, loopback = null;
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!ni.isUp() || !ni.supportsMulticast() || ni.isPointToPoint() || firstIPv4(ni) == null) continue;
            if (ni.isLoopback()) { loopback = ni; continue; }
            if (looksVirtual(ni)) continue;
            if (firstIPv4(ni).isSiteLocalAddress()) return ni;
            if (best == null) best = ni;
        }
        if (best != null) return best;
        if (loopback != null) return loopback;
        die("No network interface with multicast support was found.");
        return null;
    }
}
