package broker.grpc;

import broker.grpc.api.BrokerGrpc;
import broker.grpc.api.ListTopicsReply;
import broker.grpc.api.ListTopicsRequest;
import broker.grpc.api.TopicInfo;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;

import java.util.concurrent.TimeUnit;

/** Lists the topics and their sizes.  Usage: GrpcTopics <host:port> */
public final class GrpcTopics {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: GrpcTopics <host:port>");
            System.exit(2);
        }
        ManagedChannel channel = ManagedChannelBuilder.forTarget(args[0]).usePlaintext().build();
        try {
            ListTopicsReply r = BrokerGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(10, TimeUnit.SECONDS).listTopics(ListTopicsRequest.getDefaultInstance());
            for (TopicInfo t : r.getTopicsList()) System.out.println(t.getName() + ": " + t.getSize() + " messages");
        } finally {
            channel.shutdownNow();
        }
    }
}
