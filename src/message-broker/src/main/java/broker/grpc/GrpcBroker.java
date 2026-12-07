package broker.grpc;

import broker.common.Hub;
import broker.common.Log;
import broker.common.Message;
import broker.common.MessageStore;
import broker.common.TokenStore;
import broker.grpc.api.BrokerGrpc;
import broker.grpc.api.ListTopicsReply;
import broker.grpc.api.ListTopicsRequest;
import broker.grpc.api.PublishReply;
import broker.grpc.api.PublishRequest;
import broker.grpc.api.SubscribeRequest;
import broker.grpc.api.TopicInfo;
import com.google.protobuf.Timestamp;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

/**
 * Part 2: the same broker over gRPC. The contract is src/main/proto/broker.proto;
 * the classes BrokerGrpc, PublishRequest, ... are generated from it by protoc.
 * The storage, the queue and the delivery (broker.common) are exactly those of Part 1.
 */
public final class GrpcBroker {
    private static final int MAX_BODY = 1 << 20;

    // The interceptor copies the metadata (the "headers") and the address of the client into the Context,
    // so the service methods can read them.
    private static final Context.Key<Metadata> HEADERS = Context.key("headers");
    private static final Context.Key<String> CLIENT = Context.key("client");
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private static final class ContextInterceptor implements ServerInterceptor {
        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            SocketAddress addr = call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
            Context ctx = Context.current()
                    .withValue(HEADERS, headers)
                    .withValue(CLIENT, String.valueOf(addr).replaceFirst("^/", ""));
            return Contexts.interceptCall(ctx, call, headers, next);
        }
    }

    private static final class BrokerService extends BrokerGrpc.BrokerImplBase {
        private final MessageStore store;
        private final Hub hub;
        private final TokenStore tokens; // null = anybody may publish

        BrokerService(MessageStore store, Hub hub, TokenStore tokens) {
            this.store = store;
            this.hub = hub;
            this.tokens = tokens;
        }

        // ------------------------------------------------------------ Publish (unary)
        @Override
        public void publish(PublishRequest req, StreamObserver<PublishReply> out) {
            String client = CLIENT.get();
            String topic = req.getTopic();
            try {
                checkTopic(topic);
                String sender;
                if (tokens != null) { // Task 3: metadata  authorization: Bearer <token>
                    String h = HEADERS.get().get(AUTHORIZATION);
                    TokenStore.Grant g = null;
                    if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7)) g = tokens.find(h.substring(7).trim());
                    if (g == null)
                        throw Status.UNAUTHENTICATED.withDescription("missing or unknown token").asRuntimeException();
                    if (!g.allows(topic))
                        throw Status.PERMISSION_DENIED
                                .withDescription(g.name() + " may not publish to " + topic).asRuntimeException();
                    sender = g.name();
                } else {
                    sender = req.getSender();
                    if (sender.isBlank() || sender.length() > 100)
                        throw Status.INVALID_ARGUMENT.withDescription("sender must be 1-100 characters").asRuntimeException();
                }
                if (req.getBody().isBlank())
                    throw Status.INVALID_ARGUMENT.withDescription("body must not be empty").asRuntimeException();
                if (req.getBody().getBytes(StandardCharsets.UTF_8).length > MAX_BODY)
                    throw Status.INVALID_ARGUMENT.withDescription("body too large").asRuntimeException();

                Message m = store.publish(topic, sender, req.getBody());   // id + time + disk + queue
                out.onNext(PublishReply.newBuilder().setId(m.id()).setTime(toTimestamp(m.time())).build());
                out.onCompleted();                                          // at once
                Log.line("PUBLISH", client, topic, m.id(), "OK from " + sender);
            } catch (StatusRuntimeException e) {
                Log.line("PUBLISH", client, topic, "-", e.getStatus().getCode() + " " + e.getStatus().getDescription());
                out.onError(e);
            } catch (Throwable t) { // the broker never crashes because of a request
                Log.line("PUBLISH", client, topic, "-", "INTERNAL " + t);
                out.onError(Status.INTERNAL.withDescription("internal error").asRuntimeException());
            }
        }

        // ------------------------------------------------------ Subscribe (server stream)
        @Override
        public void subscribe(SubscribeRequest req, StreamObserver<broker.grpc.api.Message> out) {
            ServerCallStreamObserver<broker.grpc.api.Message> so =
                    (ServerCallStreamObserver<broker.grpc.api.Message>) out;
            String client = CLIENT.get();
            String topic = req.getTopic();
            if (!MessageStore.VALID_TOPIC.matcher(topic).matches()) {
                Log.line("SUBSCRIBE", client, topic, "-", "INVALID_ARGUMENT");
                so.onError(Status.INVALID_ARGUMENT.withDescription("invalid topic name").asRuntimeException());
                return;
            }
            Hub.Subscription sub = hub.subscribe(client, topic);
            Log.line("SUBSCRIBE", client, topic, "-", "OK stream opened");
            try {
                // The stream stays open: this thread writes every new message of the topic into it.
                while (!sub.isClosed() && !so.isCancelled()) {
                    Message m = sub.poll(1, TimeUnit.SECONDS);
                    if (m == null) continue;
                    so.onNext(toProto(m));
                    Log.line("DELIVER", client, topic, m.id(), "OK");
                }
                if (so.isCancelled()) {
                    Log.line("SUBSCRIBE", client, topic, "-", "subscriber gone, forgotten");
                } else {
                    so.onError(Status.RESOURCE_EXHAUSTED.withDescription("subscriber too slow").asRuntimeException());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                Log.line("DELIVER", client, topic, "-", "FAILED " + t);
            } finally {
                hub.unsubscribe(sub);
            }
        }

        // --------------------------------------------------------------- ListTopics
        @Override
        public void listTopics(ListTopicsRequest req, StreamObserver<ListTopicsReply> out) {
            try {
                ListTopicsReply.Builder b = ListTopicsReply.newBuilder();
                for (MessageStore.TopicInfo t : store.topics())
                    b.addTopics(TopicInfo.newBuilder().setName(t.name()).setSize(t.size()));
                out.onNext(b.build());
                out.onCompleted();
                Log.line("LIST", CLIENT.get(), "-", "-", "OK");
            } catch (Throwable t) {
                Log.line("LIST", CLIENT.get(), "-", "-", "INTERNAL " + t);
                out.onError(Status.INTERNAL.withDescription("internal error").asRuntimeException());
            }
        }

        private static void checkTopic(String topic) {
            if (!MessageStore.VALID_TOPIC.matcher(topic).matches())
                throw Status.INVALID_ARGUMENT
                        .withDescription("invalid topic name (letters, digits, - and _, up to 64)").asRuntimeException();
        }
    }

    private static Timestamp toTimestamp(Instant t) {
        return Timestamp.newBuilder().setSeconds(t.getEpochSecond()).setNanos(t.getNano()).build();
    }

    private static broker.grpc.api.Message toProto(Message m) {
        return broker.grpc.api.Message.newBuilder()
                .setId(m.id()).setTopic(m.topic()).setSender(m.sender()).setBody(m.body())
                .setTime(toTimestamp(m.time())).build();
    }

    public static void main(String[] args) throws Exception {
        int port = 50051;
        Path data = Path.of("data");
        Path tokenFile = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--data" -> data = Path.of(args[++i]);
                case "--tokens" -> tokenFile = Path.of(args[++i]);
                default -> {
                    System.err.println("Usage: GrpcBroker [--port 50051] [--data data] [--tokens tokens.json]");
                    System.exit(2);
                }
            }
        }
        Log.init(Path.of("broker.log"));
        Hub hub = new Hub();
        MessageStore store = new MessageStore(data, hub.incoming());
        TokenStore tokens = tokenFile == null ? null : TokenStore.load(tokenFile);
        hub.startDelivery();

        Server server = ServerBuilder.forPort(port)
                .addService(ServerInterceptors.intercept(new BrokerService(store, hub, tokens), new ContextInterceptor()))
                .build()
                .start();
        Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown));
        System.out.println("gRPC broker on port " + port + ", data in " + data.toAbsolutePath()
                + ", publishing " + (tokens == null ? "open to everybody"
                : "needs a token (" + tokens.size() + " tokens)"));
        server.awaitTermination();
    }
}
