package ai.pipestream.email;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.email.server.EmailParseServiceImpl;
import ai.pipestream.email.v1.EmailChunk;
import ai.pipestream.email.v1.EmailParseServiceGrpc;
import ai.pipestream.email.v1.ParseEmailOptions;
import ai.pipestream.email.v1.ParseEmailRequest;
import ai.pipestream.email.v1.ParseEmailResponse;
import com.google.protobuf.ByteString;
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A client decides how fast it reads. The parse must not run ahead of it,
 * because what it sends too early waits in this server's memory, and a client
 * that has stopped reading must not keep a slot. The server has one slot, and
 * the client here takes only the events it asks for.
 */
class SlowReaderTest {

  private static final int ATTACHMENTS = 200;
  /** The envelope, the body, the attachments and the trailer. */
  private static final int EVENTS = ATTACHMENTS + 3;

  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  /** What the service handed to gRPC, and how it ended each call. */
  private final AtomicInteger written = new AtomicInteger();
  private final BlockingQueue<Status> ended = new LinkedBlockingQueue<>();
  private EmailParseServiceImpl service;
  private Server server;
  private ManagedChannel channel;

  private void start(Duration idleTimeout) throws Exception {
    String name = InProcessServerBuilder.generateName();
    server = serve(InProcessServerBuilder.forName(name), idleTimeout);
    channel = InProcessChannelBuilder.forName(name).build();
  }

  private Server serve(ServerBuilder<?> builder, Duration idleTimeout) throws Exception {
    service = new EmailParseServiceImpl(64L << 20, 2 << 20, 1, executor, idleTimeout);
    return builder
        .addService(service)
        .intercept(new ServerInterceptor() {
          @Override
          public <Q, R> ServerCall.Listener<Q> interceptCall(
              ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
            return next.startCall(new SimpleForwardingServerCall<>(call) {
              @Override
              public void sendMessage(R message) {
                written.incrementAndGet();
                super.sendMessage(message);
              }

              @Override
              public void close(Status status, Metadata trailers) {
                ended.add(status);
                super.close(status, trailers);
              }
            }, headers);
          }
        })
        .maxInboundMessageSize(64 << 20)
        .build()
        .start();
  }

  @AfterEach
  void stop() throws Exception {
    channel.shutdownNow();
    server.shutdownNow();
    channel.awaitTermination(5, TimeUnit.SECONDS);
    executor.shutdown();
  }

  /** A call that takes only the events asked for with {@link #take}. */
  private static final class Reader
      implements ClientResponseObserver<ParseEmailRequest, ParseEmailResponse> {
    private final List<ParseEmailResponse> events = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Status> status = new CompletableFuture<>();
    private ClientCallStreamObserver<ParseEmailRequest> requests;

    @Override
    public void beforeStart(ClientCallStreamObserver<ParseEmailRequest> requests) {
      this.requests = requests;
      requests.disableAutoRequestWithInitial(1);
    }

    private void take(int count) {
      requests.request(count);
    }

    @Override
    public void onNext(ParseEmailResponse event) {
      events.add(event);
    }

    @Override
    public void onError(Throwable error) {
      status.complete(Status.fromThrowable(error));
    }

    @Override
    public void onCompleted() {
      status.complete(Status.OK);
    }

    private Status.Code code() throws Exception {
      return status.get(30, TimeUnit.SECONDS).getCode();
    }
  }

  /** Uploads a whole message; the reader takes one event. */
  private Reader call(byte[] message) {
    Reader reader = new Reader();
    EmailParseServiceGrpc.newStub(channel).parseEmail(reader);
    reader.requests.onNext(ParseEmailRequest.newBuilder()
        .setOptions(ParseEmailOptions.newBuilder()
            .setDocumentId("slow reader")
            .setIncludeAttachmentBytes(true))
        .build());
    reader.requests.onNext(ParseEmailRequest.newBuilder()
        .setChunk(EmailChunk.newBuilder()
            .setData(ByteString.copyFrom(message))
            .setComplete(true))
        .build());
    reader.requests.onCompleted();
    return reader;
  }

  /** Waits until the parse has written all it will for now. */
  private int writtenAtRest() throws InterruptedException {
    int before = -1;
    int now = written.get();
    while (now == 0 || now != before) {
      Thread.sleep(300);
      before = now;
      now = written.get();
    }
    return now;
  }

  @Test
  @DisplayName("the parse waits for a client that does not read, and sends it everything later")
  void theParseWaitsForItsClient() throws Exception {
    start(Duration.ofSeconds(30));
    Reader reader = call(EmlFixtures.manyAttachments(ATTACHMENTS));
    assertThat(writtenAtRest()).as("events in this server's memory").isLessThanOrEqualTo(3);

    reader.take(50);
    assertThat(writtenAtRest()).as("as many as were asked for, and a few").isBetween(51, 53);

    reader.take(EVENTS);
    assertThat(reader.code()).isEqualTo(Status.Code.OK);
    assertThat(reader.events).hasSize(EVENTS);
    assertThat(reader.events.getFirst().hasEmailInfo()).isTrue();
    assertThat(reader.events.get(1).hasBodyPart()).isTrue();
    assertThat(reader.events.subList(2, EVENTS - 1).stream()
        .map(event -> event.getAttachment().getIndex()).toList())
        .as("every attachment, in order")
        .isEqualTo(IntStream.range(0, ATTACHMENTS).boxed().toList());
    assertThat(reader.events.getLast().hasStatus()).isTrue();
  }

  @Test
  @DisplayName("over a real connection the parse waits by the bytes that are left to send")
  void bytesLeftToSendAreBounded() throws Exception {
    server = serve(Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create()),
        Duration.ofSeconds(30));
    channel = Grpc.newChannelBuilder(
        "127.0.0.1:" + server.getPort(), InsecureChannelCredentials.create()).build();
    int attachments = 30;
    Reader reader = call(EmlFixtures.manyAttachments(attachments, new byte[1 << 20]));
    // One MiB waits here at most before the next event is added, and the
    // connection's own window takes about as much.
    assertThat(writtenAtRest()).isLessThanOrEqualTo(8);

    reader.take(attachments + 3);
    assertThat(reader.code()).isEqualTo(Status.Code.OK);
    assertThat(reader.events).hasSize(attachments + 3);
  }

  @Test
  @DisplayName("a call keeps its slot until the client has taken what went before the trailer")
  void theSlotIsKeptUntilTheEventsAreTaken() throws Exception {
    start(Duration.ofSeconds(30));
    Reader reader = call(EmlFixtures.plainText());
    writtenAtRest();
    Reader next = call(EmlFixtures.plainText());
    next.take(10);
    Thread.sleep(300);
    assertThat(next.events).as("the one slot is taken").isEmpty();

    reader.take(10);
    assertThat(reader.code()).isEqualTo(Status.Code.OK);
    assertThat(next.code()).isEqualTo(Status.Code.OK);
  }

  @Test
  @DisplayName("a client that stops reading ends DEADLINE_EXCEEDED and frees its slot")
  void aClientThatStopsReadingFreesItsSlot() throws Exception {
    start(Duration.ofMillis(500));
    call(EmlFixtures.manyAttachments(ATTACHMENTS));
    Status status = ended.poll(30, TimeUnit.SECONDS);
    assertThat(status).as("the call ended").isNotNull();
    assertThat(status.getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    assertThat(status.getDescription()).contains("the client did not take").contains("500 ms");

    Reader next = call(EmlFixtures.plainText());
    next.take(10);
    assertThat(next.code()).isEqualTo(Status.Code.OK);
    assertThat(service.metrics().render()).contains("parsed=1,rejected=1,failed=0}");
  }

  @Test
  @DisplayName("cancelling while the parse waits for the client frees the slot at once")
  void cancellingEndsTheWait() throws Exception {
    start(Duration.ofMinutes(10));
    Reader reader = call(EmlFixtures.manyAttachments(ATTACHMENTS));
    writtenAtRest();
    reader.requests.cancel("the client gave up", null);

    Reader next = call(EmlFixtures.plainText());
    next.take(10);
    assertThat(next.code()).isEqualTo(Status.Code.OK);
    assertThat(service.metrics().render()).contains("parsed=1,rejected=0,failed=0}");
  }
}
