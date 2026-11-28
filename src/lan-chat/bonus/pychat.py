#!/usr/bin/env python3
"""
LAN chat, laboratory work 3 - BONUS: the same chat written in Python.

It speaks exactly the protocol of the Java peer (see PROTOCOL.md), so Java and Python
peers can sit in the same chat, see each other, and exchange general and private
(AES-256-GCM encrypted) messages.

Only the `socket` module is used for the network (no socketserver, no chat/RPC library).
The `cryptography` package provides PBKDF2 and AES-GCM:  pip install cryptography

    python3 pychat.py <name> <port> <passphrase> [--iface-ip 192.168.1.5] [--group 239.255.42.99] [--log file]
"""
import argparse
import base64
import json
import os
import re
import socket
import struct
import sys
import threading
import time
from collections import OrderedDict

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC

MAX_DATAGRAM = 1400
MAX_TEXT = 500
HEARTBEAT_S = 5.0
TIMEOUT_S = 15.0
JOIN_WINDOW_S = 1.0
ACK_WAIT_S = 0.6
SEND_TRIES = 3
VERSION = 1

NAME_RE = re.compile(r"[A-Za-z0-9_-]{1,20}\Z")
ID_RE = re.compile(r"[0-9a-f]{16}\Z")
TYPES = {"join", "hello", "hb", "bye", "deny", "msg", "pm", "ack"}


class Bad(Exception):
    """A datagram that is not a valid message of the chat."""


# ----------------------------------------------------------------------------- wire format

def _int(o, key, lo, hi):
    v = o.get(key)
    if isinstance(v, bool) or not isinstance(v, int):
        raise Bad(f"field '{key}' is not an integer")
    if not lo <= v <= hi:
        raise Bad(f"field '{key}' out of range")
    return v


def _str(o, key, max_len):
    v = o.get(key)
    if not isinstance(v, str):
        raise Bad(f"field '{key}' is not a string")
    if len(v) > max_len:
        raise Bad(f"field '{key}' too long")
    return v


def _id(o, key):
    v = _str(o, key, 16)
    if not ID_RE.match(v):
        raise Bad(f"field '{key}' is not a peer id")
    return v


def _name(o):
    v = _str(o, "name", 64)
    if not NAME_RE.match(v):
        raise Bad("invalid user name")
    return v


def _b64(o, key, min_b, max_b):
    s = _str(o, key, 4 * max_b // 3 + 8)
    try:
        raw = base64.b64decode(s, validate=True)
    except Exception:
        raise Bad(f"field '{key}' is not base64")
    if not min_b <= len(raw) <= max_b:
        raise Bad(f"field '{key}' has a wrong size")
    return raw


def check_text(text):
    n = len(text)  # Python counts code points, like the Java peer
    if n < 1:
        raise Bad("empty text")
    if n > MAX_TEXT:
        raise Bad(f"text longer than {MAX_TEXT} characters")
    if any(ord(c) < 0x20 or 0x7F <= ord(c) <= 0x9F for c in text):
        raise Bad("control character in text")
    return text


def decode(data):
    """bytes -> dict with the validated fields. Raises Bad for anything else."""
    try:
        s = data.decode("utf-8")
    except UnicodeDecodeError:
        raise Bad("not valid UTF-8")
    try:
        o = json.loads(s, object_pairs_hook=_no_duplicates, parse_constant=_reject)
    except Bad:
        raise
    except (ValueError, RecursionError) as e:
        raise Bad(f"not valid JSON ({e})")
    if not isinstance(o, dict):
        raise Bad("JSON value is not an object")
    if _int(o, "v", 0, 1000) != VERSION:
        raise Bad("unsupported version")
    t = _str(o, "t", 8)
    if t not in TYPES:
        raise Bad(f"unknown type '{t[:12]}'")
    m = {"t": t, "id": _id(o, "id")}
    if t in ("join", "hello", "hb"):
        m["name"] = _name(o)
        m["port"] = _int(o, "port", 1, 65535)
        m["ts"] = _int(o, "ts", 1, (1 << 62) - 1)
    elif t == "bye":
        m["name"] = _name(o)
    elif t == "deny":
        m["to"] = _id(o, "to")
        m["name"] = _name(o)
    elif t == "msg":
        m["name"] = _name(o)
        m["mid"] = _int(o, "mid", 0, 1 << 53)
        m["text"] = check_text(_str(o, "text", 4 * MAX_TEXT))
    elif t == "pm":
        m["name"] = _name(o)
        m["mid"] = _int(o, "mid", 0, 1 << 53)
        m["iv"] = _b64(o, "iv", 12, 12)
        m["ct"] = _b64(o, "ct", 17, 2200)
    elif t == "ack":
        m["to"] = _id(o, "to")
        m["mid"] = _int(o, "mid", 0, 1 << 53)
    return m


def _no_duplicates(pairs):
    d = {}
    for k, v in pairs:
        if k in d:
            raise Bad(f"duplicate key '{k}'")
        d[k] = v
    return d


def _reject(const):
    raise Bad("NaN/Infinity are not allowed")


def encode(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def aad(sender_id, sender_name, mid, recipient_name):
    return f"pm1|{sender_id}|{sender_name}|{mid}|{recipient_name.lower()}".encode("utf-8")


def less(ts1, id1, ts2, id2):
    return ts1 < ts2 if ts1 != ts2 else id1 < id2


# ----------------------------------------------------------------------------- the peer

class Peer:
    def __init__(self, name, port, passphrase, group, iface_ip, log_path):
        self.name = name
        self.chat_port = port
        self.group = group
        self.iface_ip = iface_ip
        self.id = os.urandom(8).hex()
        self.join_ts = int(time.time() * 1000)
        salt = f"lanchat-lab3-v1:{port}".encode("utf-8")
        kdf = PBKDF2HMAC(algorithm=hashes.SHA256(), length=32, salt=salt, iterations=200_000)
        self.aead = AESGCM(kdf.derive(passphrase.encode("utf-8")))

        self.peers = {}            # id -> dict(name, addr, port, last_seen)
        self.lock = threading.RLock()
        self.pending = {}          # mid -> (target id, Event)
        self.seen = OrderedDict()
        self.counter = 1
        self.closed = threading.Event()
        self.joined = False
        self.join_failure = None
        self.out_lock = threading.Lock()
        self.log_file = open(log_path, "a", encoding="utf-8")
        self.log_lock = threading.Lock()

        # mcast: all addresses, shared port, joined to the group
        self.mcast = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        self.mcast.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if hasattr(socket, "SO_REUSEPORT") and sys.platform != "linux":
            self.mcast.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
        self.mcast.bind(("", port))
        mreq = struct.pack("4s4s", socket.inet_aton(group), socket.inet_aton(iface_ip))
        self.mcast.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
        self.mcast.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(iface_ip))
        self.mcast.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 1)
        self.mcast.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_LOOP, 1)
        self.mcast.settimeout(0.5)
        # ucast: private socket on an ephemeral port that only this peer owns
        self.ucast = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
        self.ucast.bind(("", 0))
        self.ucast.settimeout(0.5)
        self.uport = self.ucast.getsockname()[1]

    # -- output and log
    def say(self, line):
        with self.out_lock:
            print(line, flush=True)

    def _log(self, direction, endpoint, kind, size, note=""):
        ts = time.strftime("%Y-%m-%d %H:%M:%S") + f".{int(time.time() * 1000) % 1000:03d}"
        ep = f"{endpoint[0]}:{endpoint[1]}"
        with self.log_lock:
            self.log_file.write(f"{ts} {direction:<4} {ep} {kind} {size}B" + (f"  {note}" if note else "") + "\n")
            self.log_file.flush()

    def info(self, text):
        ts = time.strftime("%Y-%m-%d %H:%M:%S") + f".{int(time.time() * 1000) % 1000:03d}"
        with self.log_lock:
            self.log_file.write(f"{ts} INFO {text}\n")
            self.log_file.flush()

    # -- sending
    def multicast(self, kind, data):
        dst = (self.group, self.chat_port)
        try:
            self.mcast.sendto(data, dst)
            self._log("SEND", dst, kind, len(data))
        except OSError as e:
            self._log("SEND", dst, kind, len(data), f"FAILED: {e}")

    def unicast(self, kind, data, dst, note=""):
        try:
            self.ucast.sendto(data, dst)
            self._log("SEND", dst, kind, len(data), note)
        except OSError as e:
            self._log("SEND", dst, kind, len(data), f"FAILED: {e}")

    def presence(self, t):
        return encode({"v": VERSION, "t": t, "id": self.id, "name": self.name,
                       "port": self.uport, "ts": self.join_ts})

    def bye(self):
        return encode({"v": VERSION, "t": "bye", "id": self.id, "name": self.name})

    # -- lifecycle
    def start(self):
        for sock, name in ((self.mcast, "rx-multicast"), (self.ucast, "rx-unicast")):
            threading.Thread(target=self.rx_loop, args=(sock,), name=name, daemon=True).start()
        t0 = time.time()
        self.multicast("join", self.presence("join"))
        second = False
        while time.time() - t0 < JOIN_WINDOW_S and self.join_failure is None:
            if not second and time.time() - t0 >= 0.4:
                self.multicast("join", self.presence("join"))
                second = True
            time.sleep(0.02)
        if self.join_failure:
            self.multicast("bye", self.bye())
            self.multicast("bye", self.bye())
            self.close_sockets()
            raise RuntimeError(self.join_failure)
        self.joined = True
        self.info(f"joined as {self.name} id={self.id} unicast-port={self.uport}")
        threading.Thread(target=self.timer_loop, daemon=True).start()

    def timer_loop(self):
        next_hb = time.time() + HEARTBEAT_S
        while not self.closed.wait(1.0):
            now = time.time()
            if now >= next_hb:
                self.multicast("hb", self.presence("hb"))
                next_hb = now + HEARTBEAT_S
            with self.lock:
                for pid, p in list(self.peers.items()):
                    if now - p["last_seen"] > TIMEOUT_S:
                        del self.peers[pid]
                        self.info(f"{p['name']} timed out")
                        self.say(f"* {p['name']} left the chat (no heartbeat for {int(TIMEOUT_S)} s)")

    def close_sockets(self):
        for s in (self.mcast, self.ucast):
            try:
                s.close()
            except OSError:
                pass

    def shutdown(self):
        if self.closed.is_set():
            return
        self.closed.set()
        if self.joined:
            self.multicast("bye", self.bye())
            self.multicast("bye", self.bye())
        self.close_sockets()
        self.info("left the chat")
        self.log_file.close()

    def fatal(self, msg):
        self.say("* " + msg)
        self.shutdown()
        os._exit(3)

    # -- user commands
    @staticmethod
    def check_outgoing(text):
        try:
            check_text(text)
            return None
        except Bad as e:
            n = len(text)
            if n > MAX_TEXT:
                return f"Message too long: {n} characters (the limit is {MAX_TEXT})."
            return {"empty text": "Empty message."}.get(str(e), "Control characters are not allowed in messages.")

    def next_mid(self):
        with self.lock:
            mid = self.counter
            self.counter += 1
            return mid

    def send_general(self, text):
        err = self.check_outgoing(text)
        if err:
            return self.say("* " + err)
        data = encode({"v": VERSION, "t": "msg", "id": self.id, "name": self.name,
                       "mid": self.next_mid(), "text": text})
        if len(data) > MAX_DATAGRAM:
            return self.say(f"* Message does not fit in one datagram ({len(data)} > {MAX_DATAGRAM} bytes). Shorten it.")
        self.multicast("msg", data)
        self.say(f"[general] {self.name}: {text}")

    def find_by_name(self, name):
        with self.lock:
            for pid, p in self.peers.items():
                if p["name"].lower() == name.lower():
                    return pid, dict(p)
        return None, None

    def send_private(self, target, text):
        err = self.check_outgoing(text)
        if err:
            return self.say("* " + err)
        pid, p = self.find_by_name(target)
        if pid is None:
            return self.say(f"* No user named '{target}' is online.")
        mid = self.next_mid()
        iv = os.urandom(12)  # fresh random nonce for every message
        ct = self.aead.encrypt(iv, text.encode("utf-8"), aad(self.id, self.name, mid, p["name"]))
        data = encode({"v": VERSION, "t": "pm", "id": self.id, "name": self.name, "mid": mid,
                       "iv": base64.b64encode(iv).decode(), "ct": base64.b64encode(ct).decode()})
        if len(data) > MAX_DATAGRAM:
            return self.say(f"* Message does not fit in one datagram ({len(data)} > {MAX_DATAGRAM} bytes). Shorten it.")
        self.say(f"[private] {self.name} -> {p['name']}: {text}")
        event = threading.Event()
        self.pending[mid] = (pid, event)

        def worker():
            try:
                for attempt in range(1, SEND_TRIES + 1):
                    with self.lock:
                        cur = self.peers.get(pid)
                        dst = (cur["addr"], cur["port"]) if cur else None
                    if dst is None:
                        return self.say(f"* Message to {p['name']} was not delivered: the user left.")
                    self.unicast("pm", data, dst, f"try {attempt}")
                    if event.wait(ACK_WAIT_S):
                        return
                self.say(f"* Message to {p['name']} was NOT confirmed after {SEND_TRIES} tries.")
            finally:
                self.pending.pop(mid, None)

        threading.Thread(target=worker, daemon=True).start()

    def print_users(self):
        with self.lock:
            rows = sorted(self.peers.values(), key=lambda p: p["name"].lower())
            now = time.time()
            self.say(f"Online ({len(rows) + 1}):")
            self.say(f"  {self.name} (you)  port {self.uport}")
            for p in rows:
                self.say(f"  {p['name']}  {p['addr']}:{p['port']}  last heard {int(now - p['last_seen'])} s ago")

    def online_names(self):
        with self.lock:
            return sorted((p["name"] for p in self.peers.values()), key=str.lower)

    # -- receiving
    def rx_loop(self, sock):
        while not self.closed.is_set():
            try:
                data, src = sock.recvfrom(65536)
            except socket.timeout:
                continue
            except OSError:
                if self.closed.is_set():
                    return
                time.sleep(0.05)
                continue
            try:
                self.handle(data, src)
            except Exception as e:  # nothing a datagram contains may crash the chat
                self._log("DROP", src, "?", len(data), f"internal error: {e!r}")

    def handle(self, data, src):
        n = len(data)
        try:
            if n > MAX_DATAGRAM:
                raise Bad(f"datagram too long ({n} > {MAX_DATAGRAM} bytes)")
            m = decode(data)
        except Bad as e:
            return self._log("DROP", src, "?", n, str(e))
        if m["id"] == self.id:
            return self._log("RECV", src, m["t"], n, "own echo, ignored")
        t = m["t"]
        if t in ("join", "hello", "hb"):
            self.on_presence(m, src, n)
        elif t == "bye":
            self.on_bye(m, src, n)
        elif t == "deny":
            self.on_deny(m, src, n)
        elif t == "msg":
            self.on_msg(m, src, n)
        elif t == "pm":
            self.on_pm(m, src, n)
        elif t == "ack":
            self.on_ack(m, src, n)

    def mark_seen(self, key):
        with self.lock:
            if key in self.seen:
                return False
            self.seen[key] = True
            if len(self.seen) > 4096:
                self.seen.popitem(last=False)
            return True

    def on_presence(self, m, src, n):
        t = m["t"]
        reply = (src[0], m["port"])
        if m["name"].lower() == self.name.lower():
            if t == "join":
                they_win = (not self.joined) and less(m["ts"], m["id"], self.join_ts, self.id)
            else:
                they_win = (not self.joined) or less(m["ts"], m["id"], self.join_ts, self.id)
            if they_win and not self.joined:
                self.join_failure = f"The name '{self.name}' is already in use."
                self._log("RECV", src, t, n, f"name clash: {m['id']} has priority, we must give up")
            elif they_win:
                self._log("RECV", src, t, n, f"name clash after joining: {m['id']} has priority")
                self.fatal(f"Another peer with the name '{self.name}' has priority. Leaving the chat.")
            elif t == "join":
                self._log("RECV", src, t, n, "name clash: we have priority, sending deny")
                self.unicast("deny", encode({"v": VERSION, "t": "deny", "id": self.id,
                                             "to": m["id"], "name": self.name}), reply)
            else:
                self._log("RECV", src, t, n, "name clash: we have priority, ignored")
            return
        with self.lock:
            clash = next((pid for pid, p in self.peers.items()
                          if p["name"].lower() == m["name"].lower() and pid != m["id"]), None)
            if clash is not None:
                is_new = None
            else:
                is_new = m["id"] not in self.peers
                if is_new:
                    self.peers[m["id"]] = {"name": m["name"], "addr": src[0], "port": m["port"],
                                           "last_seen": time.time()}
                else:
                    p = self.peers[m["id"]]
                    p.update(addr=src[0], port=m["port"], last_seen=time.time())
        if is_new is None:
            self._log("RECV", src, t, n, f"name '{m['name']}' already used by {clash}")
            if t == "join":
                self.unicast("deny", encode({"v": VERSION, "t": "deny", "id": self.id,
                                             "to": m["id"], "name": m["name"]}), reply)
            return
        self._log("RECV", src, t, n, f"new peer {m['name']}" if is_new else "")
        if is_new and (self.joined or t != "hello"):
            self.say(f"* {m['name']} joined the chat")
            self.info(f"{m['name']} joined ({m['id']} at {src[0]}:{m['port']})")
        if t == "join":
            self.unicast("hello", self.presence("hello"), reply)

    def on_deny(self, m, src, n):
        if m["to"] != self.id:
            return self._log("RECV", src, "deny", n, "not for us, ignored")
        if self.joined:
            return self._log("RECV", src, "deny", n, "already joined, ignored")
        self.join_failure = f"The name '{self.name}' is already in use."
        self._log("RECV", src, "deny", n, "our join was refused")

    def on_bye(self, m, src, n):
        with self.lock:
            p = self.peers.pop(m["id"], None)
        if p is None:
            return self._log("RECV", src, "bye", n, "unknown peer, ignored")
        self._log("RECV", src, "bye", n, f"{p['name']} left")
        self.info(f"{p['name']} left (goodbye)")
        self.say(f"* {p['name']} left the chat")

    def on_msg(self, m, src, n):
        if not self.mark_seen(f"msg:{m['id']}:{m['mid']}"):
            return self._log("RECV", src, "msg", n, "duplicate, ignored")
        with self.lock:
            if m["id"] in self.peers:
                self.peers[m["id"]]["last_seen"] = time.time()
        self._log("RECV", src, "msg", n, "")
        self.say(f"[general] {m['name']}: {m['text']}")

    def on_pm(self, m, src, n):
        try:
            plain = self.aead.decrypt(m["iv"], m["ct"], aad(m["id"], m["name"], m["mid"], self.name))
            text = check_text(plain.decode("utf-8"))
        except InvalidTag:
            return self._log("DROP", src, "pm", n, "decryption failed (wrong key, modified, or not addressed to us)")
        except (Bad, UnicodeDecodeError):
            return self._log("DROP", src, "pm", n, "decrypted text is invalid")
        self.unicast("ack", encode({"v": VERSION, "t": "ack", "id": self.id, "to": m["id"], "mid": m["mid"]}), src)
        if not self.mark_seen(f"pm:{m['id']}:{m['mid']}"):
            return self._log("RECV", src, "pm", n, "duplicate (retransmission), re-acked, not shown again")
        with self.lock:
            if m["id"] in self.peers:
                self.peers[m["id"]]["last_seen"] = time.time()
        self._log("RECV", src, "pm", n, "decrypted ok")
        self.say(f"[private] {m['name']}: {text}")

    def on_ack(self, m, src, n):
        entry = self.pending.get(m["mid"]) if m["to"] == self.id else None
        if entry is None or entry[0] != m["id"]:
            return self._log("RECV", src, "ack", n, "unexpected ack, ignored")
        self._log("RECV", src, "ack", n, "delivered")
        entry[1].set()


# ----------------------------------------------------------------------------- main

def default_iface_ip():
    """The address of the interface that has the default route (no packet is sent)."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("192.0.2.1", 9))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def main():
    ap = argparse.ArgumentParser(description="LAN chat (Python peer, compatible with the Java peer)")
    ap.add_argument("name")
    ap.add_argument("port", type=int)
    ap.add_argument("passphrase")
    ap.add_argument("--iface-ip", default=None, help="IPv4 address of the interface for multicast")
    ap.add_argument("--group", default="239.255.42.99")
    ap.add_argument("--log", default=None)
    a = ap.parse_args()
    if not NAME_RE.match(a.name):
        sys.exit("Error: the name must be 1-20 characters: letters, digits, '_' or '-'.")
    if not 1024 <= a.port <= 65535:
        sys.exit("Error: the port must be a number between 1024 and 65535.")
    if not a.passphrase:
        sys.exit("Error: the passphrase must not be empty.")
    if not 224 <= int(a.group.split(".")[0]) <= 239:
        sys.exit(f"Error: {a.group} is not a multicast address.")
    iface_ip = a.iface_ip or default_iface_ip()
    peer = Peer(a.name, a.port, a.passphrase, a.group, iface_ip, a.log or f"chat-{a.name}-{a.port}.log")
    try:
        peer.start()
    except RuntimeError as e:
        print(f"* {e} You did not join the chat.")
        sys.exit(2)

    peer.say(f"LAN chat (Python): you are {a.name} (peer {peer.id})")
    peer.say(f"  chat port {a.port}, private port {peer.uport}, group {a.group} on {iface_ip}")
    online = peer.online_names()
    peer.say("* You joined the chat. " + ("Nobody else is online." if not online else "Online: " + ", ".join(online)))
    peer.say("Commands: text | /msg name text | /users | /quit")
    try:
        for raw in sys.stdin:
            line = raw.strip()
            if not line:
                continue
            if not line.startswith("/"):
                peer.send_general(line)
                continue
            parts = line.split(None, 2)
            if parts[0] == "/quit":
                break
            elif parts[0] == "/users":
                peer.print_users()
            elif parts[0] == "/msg":
                if len(parts) < 3:
                    peer.say("* Usage: /msg name text")
                else:
                    peer.send_private(parts[1], parts[2])
            else:
                peer.say(f"* Unknown command {parts[0]}. Commands: /msg name text, /users, /quit")
    except KeyboardInterrupt:
        pass
    finally:
        peer.shutdown()


if __name__ == "__main__":
    main()
