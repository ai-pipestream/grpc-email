package ai.pipestream.email;

import ai.pipestream.email.parse.EmlParser;
import ai.pipestream.email.parse.ParseOptions;
import ai.pipestream.email.server.EmailParseServiceImpl;
import ai.pipestream.email.v1.Attachment;
import ai.pipestream.email.v1.EmailChunk;
import ai.pipestream.email.v1.ParseEmailOptions;
import ai.pipestream.email.v1.ParseEmailRequest;
import ai.pipestream.email.v1.ParseEmailResponse;
import com.google.protobuf.UnsafeByteOperations;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/**
 * The program {@link AttachmentMemoryTest} runs in a JVM of its own, with a
 * heap too small to hold a message and its decoded attachment together. It
 * parses one message of about 60 MiB that carries one base64 attachment and
 * prints what came out, or dies of the {@code OutOfMemoryError}.
 */
final class SmallHeapParse {

  static final int ATTACHMENT_BYTES = 45 * 1024 * 1024;

  private static final int LINE_CHARS = 76;
  private static final byte[] HEAD = ("From: clerk@example.gov\r\n"
      + "To: ada@example.com\r\n"
      + "Subject: large\r\n"
      + "MIME-Version: 1.0\r\n"
      + "Content-Type: multipart/mixed; boundary=\"edge\"\r\n"
      + "\r\n"
      + "--edge\r\n"
      + "Content-Type: text/plain; charset=us-ascii\r\n"
      + "\r\n"
      + "See attached.\r\n"
      + "--edge\r\n"
      + "Content-Type: application/pdf\r\n"
      + "Content-Disposition: attachment; filename=\"large.pdf\"\r\n"
      + "Content-Transfer-Encoding: base64\r\n"
      + "\r\n").getBytes(StandardCharsets.US_ASCII);
  private static final byte[] TAIL = "\r\n--edge--\r\n".getBytes(StandardCharsets.US_ASCII);

  private SmallHeapParse() {}

  public static void main(String[] arguments) throws Exception {
    switch (arguments[0]) {
      case "parser" -> parser(encodedLength());
      // Two characters short, so the last group of four is cut and the strict
      // decoder refuses the part after having read all of it.
      case "parser-damaged" -> parser(encodedLength() - 2);
      case "service" -> service();
      default -> throw new IllegalArgumentException(arguments[0]);
    }
  }

  /** Base64 characters and the line breaks between them. */
  private static int encodedLength() {
    int characters = ATTACHMENT_BYTES / 3 * 4;
    return characters + (characters - 1) / LINE_CHARS * 2;
  }

  /** The byte of the message at {@code index}; a message this size is never held by the client. */
  private static byte messageByte(int index, int encoded) {
    if (index < HEAD.length) {
      return HEAD[index];
    }
    int inBody = index - HEAD.length;
    if (inBody >= encoded) {
      return TAIL[inBody - encoded];
    }
    int column = inBody % (LINE_CHARS + 2);
    return column < LINE_CHARS ? (byte) 'Q' : (byte) (column == LINE_CHARS ? '\r' : '\n');
  }

  private static byte[] slice(int from, int length, int encoded) {
    byte[] bytes = new byte[length];
    for (int index = 0; index < length; index++) {
      bytes[index] = messageByte(from + index, encoded);
    }
    return bytes;
  }

  private static void parser(int encoded) {
    byte[] message = slice(0, HEAD.length + encoded + TAIL.length, encoded);
    RecordingSink sink = new RecordingSink();
    EmlParser.parse(message,
        new ParseOptions("small-heap", "", "", true, false, 32L * 1024 * 1024), sink);
    print(sink.attachments, sink.warnings);
  }

  private static void service() throws InterruptedException {
    EmailParseServiceImpl service = new EmailParseServiceImpl(
        64L * 1024 * 1024, 32L * 1024 * 1024, 1, Executors.newVirtualThreadPerTaskExecutor());
    List<Attachment> attachments = new ArrayList<>();
    List<String> warnings = new ArrayList<>();
    CountDownLatch done = new CountDownLatch(1);
    StreamObserver<ParseEmailRequest> upload = service.parseEmail(new StreamObserver<>() {
      @Override
      public void onNext(ParseEmailResponse event) {
        if (event.hasAttachment()) {
          attachments.add(event.getAttachment());
        }
        if (event.hasStatus()) {
          warnings.addAll(event.getStatus().getWarningsList());
        }
      }

      @Override
      public void onError(Throwable error) {
        System.out.println("failed: " + error);
        done.countDown();
      }

      @Override
      public void onCompleted() {
        done.countDown();
      }
    });
    upload.onNext(ParseEmailRequest.newBuilder()
        .setOptions(ParseEmailOptions.newBuilder().setDocumentId("small-heap")).build());
    int encoded = encodedLength();
    int length = HEAD.length + encoded + TAIL.length;
    // An array that doubles from here is 60 MiB when the message outgrows it.
    int chunk = 60 * 1024;
    for (int from = 0; from < length; from += chunk) {
      int size = Math.min(chunk, length - from);
      upload.onNext(ParseEmailRequest.newBuilder()
          .setChunk(EmailChunk.newBuilder()
              .setData(UnsafeByteOperations.unsafeWrap(slice(from, size, encoded)))
              .setComplete(from + size == length))
          .build());
    }
    upload.onCompleted();
    done.await();
    print(attachments, warnings);
  }

  private static void print(List<Attachment> attachments, List<String> warnings) {
    for (Attachment attachment : attachments) {
      System.out.println("attachment " + attachment.getFilename() + " "
          + attachment.getSizeBytes() + " " + attachment.getData().size());
    }
    for (String warning : warnings) {
      System.out.println("warning " + warning);
    }
    // Ends the service's threads too.
    System.exit(0);
  }
}
