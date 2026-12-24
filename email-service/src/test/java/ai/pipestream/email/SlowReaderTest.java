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
import io.grpc.InsecureServerCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A client decides how fast it reads. What it has not read waits in this
 * server's memory, so all calls together may leave only so much there: here
 * 8 MiB, and a call of 30 MiB does not fit. Up to that, a client that does not
 * read must not cost anybody else a slot.
 */
@Timeout(120)
class SlowReaderTest {

  private static final long MIB = 1 << 20;
  private static final long BUDGET = 8 * MIB;
  private static final int LARGE = 30;
  /** The envelope, the body and the trailer come on top of the attachments. */
  private static final int OTHER_EVENTS = 3;
  /** What the connection takes for a client that does not read. */
  private static final int WINDOW = 256 << 10;

  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  /** The bytes the service handed to gRPC, and how it ended each call. */
  private final AtomicLong written = new AtomicLong();
  private final BlockingQueue<Status> ended = new LinkedBlockingQueue<>();
  private final List<ManagedChannel> channels = new ArrayList<>();
  private EmailParseServiceImpl service;
  private Server server;

  private void start(int slots, Duration idleTimeout, long budget) throws Exception {
    service = new EmailParseServiceImpl(64 * MIB, 2 * MIB, slots, executor, idleTimeout,
        EmailParseServiceImpl.DEFAULT_UPLOAD_TIMEOUT, budget);
    server = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create())
        .addService(service)
        .intercept(new ServerInterceptor() {
          @Override
          public <Q, R> ServerCall.Listener<Q> interceptCall(
              ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
            return next.startCall(new SimpleForwardingServerCall<>(call) {
              @Override
              public void sendMessage(R message) {
                written.addAndGet(((ParseEmailResponse) message).getSerializedSize());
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
    for (ManagedChannel channel : channels) {
      channel.shutdownNow();
    }
    server.shutdownNow();
    server.awaitTermination(5, TimeUnit.SECONDS);
    executor.shutdown();
  }

  /** A call that takes only the events asked for with {@link #take}. */
  private static final class Reader
      implements ClientResponseObserver<ParseEmailRequest, ParseEmailResponse> {
    private final List<ParseEmailResponse> events = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Status> status = new CompletableFuture<>();
    private final CompletableFuture<Void> first = new CompletableFuture<>();
    private final int initial;
    private ClientCallStreamObserver<ParseEmailRequest> requests;

    private Reader(int initial) {
      this.initial = initial;
    }

    @Override
    public void beforeStart(ClientCallStreamObserver<ParseEmailRequest> requests) {
      this.requests = requests;
      requests.disableAutoRequestWithInitial(initial);
    }

    private void take(int count) {
      requests.request(count);
    }

    @Override
    public void onNext(ParseEmailResponse event) {
      events.add(event);
      first.complete(null);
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

  /** Uploads a whole message on a connection of its own; the reader takes one event. */
  private Reader call(byte[] message) {
    return call(message, 1);
  }

  private Reader call(byte[] message, int first) {
    // A window of a fixed size, so that what the connection takes for a client
    // that does not read is known.
    ManagedChannel channel = NettyChannelBuilder.forTarget("127.0.0.1:" + server.getPort())
        .usePlaintext()
        .flowControlWindow(WINDOW)
        .build();
    channels.add(channel);
    Reader reader = new Reader(first);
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

  private static byte[] mail(int mebibytes) throws Exception {
    return EmlFixtures.manyAttachments(mebibytes, new byte[(int) MIB]);
  }

  /** Waits until the parses have written all they will for now. */
  private long writtenAtRest() throws InterruptedException {
    long before = -1;
    long now = written.get();
    while (now == 0 || now != before) {
      Thread.sleep(500);
      before = now;
      now = written.get();
    }
    return now;
  }

  private void waitUntilNothingIsUnread() throws InterruptedException {
    long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (service.unreadBytes() > 0) {
      assertThat(System.nanoTime()).as("bytes still counted: " + service.unreadBytes())
          .isLessThan(giveUp);
      Thread.sleep(10);
    }
  }

  @Test
  @DisplayName("while there is room, a client that does not read costs nobody a slot")
  void anUnreadCallGivesItsSlotBack() throws Exception {
    start(1, Duration.ofMinutes(10), 1000 * MIB);
    List<Reader> unread = List.of(call(mail(LARGE)), call(mail(LARGE)), call(mail(LARGE)));
    Reader next = call(EmlFixtures.plainText());
    next.take(10);
    assertThat(next.code()).isEqualTo(Status.Code.OK);

    // Read one after the other, as a simple client does.
    for (Reader reader : unread) {
      reader.take(LARGE + OTHER_EVENTS);
      assertThat(reader.code()).isEqualTo(Status.Code.OK);
      assertThat(reader.events).hasSize(LARGE + OTHER_EVENTS);
    }
    waitUntilNothingIsUnread();
  }

  @Test
  @DisplayName("a parse waits when the room is used up, and sends everything once it is read")
  void aParseWaitsForRoom() throws Exception {
    start(1, Duration.ofMinutes(10), BUDGET);
    Reader reader = call(mail(LARGE));
    assertThat(writtenAtRest()).as("bytes for a client that does not read")
        .isGreaterThan(BUDGET / 2).isLessThanOrEqualTo(BUDGET);

    reader.take(5);
    assertThat(writtenAtRest()).as("a few more").isLessThanOrEqualTo(BUDGET + 5 * MIB + WINDOW);

    reader.take(LARGE);
    assertThat(reader.code()).isEqualTo(Status.Code.OK);
    assertThat(reader.events).hasSize(LARGE + OTHER_EVENTS);
    assertThat(reader.events.getFirst().hasEmailInfo()).isTrue();
    assertThat(reader.events.get(1).hasBodyPart()).isTrue();
    assertThat(reader.events.subList(2, LARGE + 2).stream()
        .map(event -> event.getAttachment().getIndex()).toList())
        .as("every attachment, in order")
        .isEqualTo(IntStream.range(0, LARGE).boxed().toList());
    assertThat(reader.events.getLast().hasStatus()).isTrue();
    waitUntilNothingIsUnread();
  }

  @Test
  @DisplayName("calls that have ended count until they are read, so no number of them adds up")
  void endedCallsStillCount() throws Exception {
    start(4, Duration.ofMillis(300), BUDGET);
    List<Reader> unread = new ArrayList<>();
    for (int call = 0; call < 12; call++) {
      unread.add(call(mail(3)));
    }
    for (int call = 0; call < 12; call++) {
      assertThat(ended.poll(30, TimeUnit.SECONDS)).as("call " + call + " ended").isNotNull();
    }
    assertThat(written.get()).as("bytes for clients that do not read")
        .isLessThanOrEqualTo(BUDGET + 12 * WINDOW);
    assertThat(service.unreadBytes()).isGreaterThan(BUDGET / 2);

    for (Reader reader : unread) {
      reader.take(10);
      assertThat(reader.code()).isIn(Status.Code.OK, Status.Code.RESOURCE_EXHAUSTED);
    }
    waitUntilNothingIsUnread();
    Reader next = call(mail(LARGE));
    next.take(LARGE + OTHER_EVENTS);
    assertThat(next.code()).isEqualTo(Status.Code.OK);
  }

  @Test
  @DisplayName("a call that gets no room ends RESOURCE_EXHAUSTED and frees its slot")
  void aCallWithoutRoomEnds() throws Exception {
    start(1, Duration.ofMillis(500), BUDGET);
    Reader reader = call(mail(LARGE));
    Status status = ended.poll(30, TimeUnit.SECONDS);
    assertThat(status).as("the call ended").isNotNull();
    assertThat(status.getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(status.getDescription())
        .contains("its clients have not taken").contains("read all open calls");

    // The status waits behind what was sent, so ending the call freed nothing.
    Thread.sleep(300);
    assertThat(service.unreadBytes()).isGreaterThan(BUDGET / 2);

    // The room that is left is for a client that reads.
    Reader next = call(mail(LARGE));
    next.take(LARGE + OTHER_EVENTS);
    assertThat(next.code()).isEqualTo(Status.Code.OK);
    assertThat(service.metrics().render()).contains("parsed=1,rejected=1,failed=0}");

    reader.take(LARGE + OTHER_EVENTS);
    assertThat(reader.code()).as("what was sent, and then why it stops")
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(reader.events).hasSizeBetween(3, 12);
    waitUntilNothingIsUnread();
  }

  @Test
  @DisplayName("an envelope or a body that is not read counts like an attachment")
  void everyUnreadEventCounts() throws Exception {
    start(1, Duration.ofMinutes(10), 1000 * MIB);
    int lines = 3 * (int) MIB / 17;
    String headers = "From: a@example.com\r\nTo: b@example.com\r\n";
    for (String mail : List.of(
        headers + "Subject: long\r\n" + " A line of text\r\n".repeat(lines / 2) + "\r\nshort\r\n",
        headers + "Subject: short\r\n\r\n" + "A line of text.\r\n".repeat(lines))) {
      Reader reader = call(mail.getBytes(StandardCharsets.UTF_8), 0);
      Status status = ended.poll(30, TimeUnit.SECONDS);
      assertThat(status).isNotNull();
      assertThat(status.isOk()).as(status.toString()).isTrue();
      Thread.sleep(300);
      assertThat(service.unreadBytes()).isGreaterThan(2 * MIB);

      reader.take(OTHER_EVENTS);
      assertThat(reader.code()).isEqualTo(Status.Code.OK);
      waitUntilNothingIsUnread();
    }
  }

  @Test
  @DisplayName("a client that is less than 1 MiB behind keeps up, and gets the room kept for it")
  void aClientALittleBehindKeepsUp() throws Exception {
    start(2, Duration.ofMinutes(10), BUDGET);
    Reader unread = call(mail(LARGE));
    long before = writtenAtRest();

    Reader reader = call(EmlFixtures.manyAttachments(60, new byte[100 << 10]));
    reader.first.get(30, TimeUnit.SECONDS);
    // The connection takes 256 KiB of it. gRPC's own mark, of 32 KiB, would
    // stop the parse soon after that.
    assertThat(writtenAtRest() - before).as("bytes for the client that is a little behind")
        .isBetween(MIB, MIB + 2 * WINDOW + (200 << 10));

    reader.take(60 + OTHER_EVENTS);
    assertThat(reader.code()).isEqualTo(Status.Code.OK);
    assertThat(unread.status).isNotDone();
  }

  @Test
  @DisplayName("cancelling while the parse waits frees the slot and the room at once")
  void cancellingEndsTheWait() throws Exception {
    start(1, Duration.ofMinutes(10), BUDGET);
    Reader reader = call(mail(LARGE));
    writtenAtRest();
    reader.requests.cancel("the client gave up", null);

    Reader next = call(EmlFixtures.plainText());
    next.take(10);
    assertThat(next.code()).isEqualTo(Status.Code.OK);
    assertThat(service.metrics().render()).contains("parsed=1,rejected=0,failed=0}");
    waitUntilNothingIsUnread();
  }
}
