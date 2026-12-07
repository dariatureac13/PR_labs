package broker.common;

import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The delivery side of the broker, shared by Part 1 (HTTP) and Part 2 (gRPC).
 *
 * Publish requests are the PRODUCERS: the store puts every new message in incoming().
 * The delivery task is the single CONSUMER: it takes messages out of the queue, in order,
 * and puts each one in the outbox of every subscriber of the topic. The thread of each
 * subscriber writes its outbox to the network, so one slow subscriber never blocks the others.
 */
public final class Hub {

    public static final class Subscription {
        public final String client;
        public final String topic;
        private final BlockingQueue<Message> outbox = new LinkedBlockingQueue<>(10_000);
        private volatile boolean closed;

        Subscription(String client, String topic) {
            this.client = client;
            this.topic = topic;
        }

        /** Next message for this subscriber, or null after the timeout. */
        public Message poll(long timeout, TimeUnit unit) throws InterruptedException {
            return outbox.poll(timeout, unit);
        }

        public boolean isClosed() { return closed; }

        void close() { closed = true; }
    }

    private final BlockingQueue<Message> incoming = new LinkedBlockingQueue<>();
    private final Map<String, List<Subscription>> subscribers = new ConcurrentHashMap<>();

    public BlockingQueue<Message> incoming() { return incoming; }

    public Subscription subscribe(String client, String topic) {
        Subscription s = new Subscription(client, topic);
        subscribers.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>()).add(s);
        return s;
    }

    /** Forgets a subscriber (it is gone, or it was too slow). Safe to call twice. */
    public void unsubscribe(Subscription s) {
        s.close();
        List<Subscription> list = subscribers.get(s.topic);
        if (list != null) list.remove(s);
    }

    /** Starts the background delivery task. */
    public void startDelivery() {
        Thread t = new Thread(this::deliveryLoop, "delivery");
        t.setDaemon(true);
        t.start();
    }

    private void deliveryLoop() {
        while (true) {
            try {
                Message m = incoming.take();
                for (Subscription s : subscribers.getOrDefault(m.topic(), List.of())) {
                    if (!s.outbox.offer(m)) { // the subscriber does not read: do not let it grow forever
                        Log.line("DROP", s.client, m.topic(), m.id(), "subscriber too slow, disconnected");
                        unsubscribe(s);
                    }
                }
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) { // the delivery task never dies
                Log.line("ERROR", "-", "-", "-", "delivery: " + t);
            }
        }
    }
}
