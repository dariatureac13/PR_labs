package broker.grpc;

import broker.grpc.api.BrokerGrpc;
import broker.grpc.api.PublishReply;
import broker.grpc.api.PublishRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Publishes every line that the user types.  Usage: GrpcPublisher <host:port> <topic> <user> [token] */
public final class GrpcPublisher {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: GrpcPublisher <host:port> <topic> <user> [token]   (or set BROKER_TOKEN)");
            System.exit(2);
        }
        String target = args[0];
        String topic = args[1];
        String user = args[2];
        String token = args.length > 3 ? args[3] : System.getenv("BROKER_TOKEN");

        ManagedChannel channel = ManagedChannelBuilder.forTarget(target).usePlaintext().build();
        BrokerGrpc.BrokerBlockingStub stub = BrokerGrpc.newBlockingStub(channel);
        if (token != null) { // the token travels in the metadata, as the header does in HTTP
            Metadata md = new Metadata();
            md.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
            stub = stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(md));
        }

        System.out.println("Publishing to [" + topic + "] as " + user + ". Type a line and press Enter (Ctrl+D to stop).");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) continue;
            try {
                PublishReply r = stub.withDeadlineAfter(10, TimeUnit.SECONDS).publish(
                        PublishRequest.newBuilder().setTopic(topic).setSender(user).setBody(line).build());
                System.out.println("  queued as #" + r.getId());
            } catch (StatusRuntimeException e) {
                System.out.println("  rejected: " + e.getStatus().getCode() + " " + e.getStatus().getDescription());
            }
        }
        channel.shutdownNow();
    }
}
