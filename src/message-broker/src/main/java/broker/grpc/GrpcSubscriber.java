package broker.grpc;

import broker.grpc.api.BrokerGrpc;
import broker.grpc.api.Message;
import broker.grpc.api.SubscribeRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.StatusRuntimeException;

import java.util.Iterator;

/** Shows each message of a topic as it arrives.  Usage: GrpcSubscriber <host:port> <topic> */
public final class GrpcSubscriber {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: GrpcSubscriber <host:port> <topic>");
            System.exit(2);
        }
        String target = args[0];
        String topic = args[1];
        ManagedChannel channel = ManagedChannelBuilder.forTarget(target).usePlaintext().build();
        BrokerGrpc.BrokerBlockingStub stub = BrokerGrpc.newBlockingStub(channel); // no deadline: the stream stays open

        System.out.println("Subscribed to [" + topic + "] on " + target + " (Ctrl+C to stop)");
        while (true) { // if the broker stops or restarts, subscribe again
            try {
                Iterator<Message> it = stub.subscribe(SubscribeRequest.newBuilder().setTopic(topic).build());
                while (it.hasNext()) {
                    Message m = it.next();
                    System.out.println("[" + m.getTopic() + "] " + m.getSender() + ": " + m.getBody());
                }
                System.out.println("(the broker closed the stream)");
            } catch (StatusRuntimeException e) {
                System.out.println("(" + e.getStatus().getCode() + ": " + e.getStatus().getDescription() + ")");
            }
            System.out.println("(trying again in 2 s)");
            Thread.sleep(2000);
        }
    }
}
