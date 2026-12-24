package ai.pipestream.email.parse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.email.v1.Attachment;
import ai.pipestream.email.v1.BodyPart;
import ai.pipestream.email.v1.EmailInfo;
import com.google.protobuf.ByteString;
import jakarta.mail.internet.MimeUtility;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Where attachment bytes and upload bytes are collected, without a message around them. */
class PayloadProbeUnitTest {

  private static byte[] random(int length) {
    byte[] bytes = new byte[length];
    new Random(length).nextBytes(bytes);
    return bytes;
  }

  /** Counts what is read through it and how often its end is reached. */
  private static final class Counting extends FilterInputStream {
    private long read;
    private int ends;

    private Counting(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      int value = super.read();
      count(value < 0 ? -1 : 1);
      return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      int count = super.read(buffer, offset, length);
      count(count);
      return count;
    }

    private void count(int bytes) {
      if (bytes < 0) {
        ends++;
      } else {
        read += bytes;
      }
    }
  }

  @Test
  @DisplayName("a base64 part is read once, measured, and not kept")
  void measuresWithoutKeeping() throws Exception {
    byte[] payload = random(1_000_003);
    Counting decoded = new Counting(MimeUtility.decode(
        new ByteArrayInputStream(Base64.getMimeEncoder().encode(payload)), "base64"));
    PayloadProbe probe = PayloadProbe.keepingUpTo(PayloadProbe.KEEP_NOTHING);
    decoded.transferTo(probe);

    assertThat(probe.size()).isEqualTo(payload.length);
    assertThat(probe.head())
        .isEqualTo(Arrays.copyOf(payload, PayloadProbe.HEAD_LENGTH));
    assertThat(probe.isKept()).isFalse();
    assertThat(decoded.read).isEqualTo(payload.length);
    assertThat(decoded.ends).isEqualTo(1);
    assertThatThrownBy(probe::takeBytes).isInstanceOf(IllegalStateException.class);
  }

  @Test
  @DisplayName("a payload at the limit is kept, one byte more drops it and is still counted")
  void keepsUpToTheLimit() {
    int limit = 700_000;
    byte[] payload = random(limit + 1);
    PayloadProbe probe = PayloadProbe.keepingUpTo(limit);
    for (int at = 0; at < limit; at += 7_000) {
      probe.write(payload, at, 7_000);
    }
    assertThat(probe.isKept()).isTrue();
    PayloadProbe over = PayloadProbe.keepingUpTo(limit);
    over.write(payload, 0, limit);
    over.write(payload[limit]);

    assertThat(probe.takeBytes()).isEqualTo(ByteString.copyFrom(payload, 0, limit));
    assertThat(probe.isKept()).as("handed over once").isFalse();
    assertThat(over.isKept()).isFalse();
    assertThat(over.size()).isEqualTo(limit + 1L);
  }

  @Test
  @DisplayName("a container is kept whole however it arrives and whatever the limit, a near one is not")
  void keepsContainers() {
    byte[] container = random(50_000);
    byte[] signature = {0x78, (byte) 0x9F, 0x3E, 0x22};
    System.arraycopy(signature, 0, container, 0, signature.length);
    for (long limit : new long[] {PayloadProbe.KEEP_NOTHING, 0, 3, 10, 100_000}) {
      for (int step : new int[] {1, 5, 7, container.length}) {
        PayloadProbe probe = PayloadProbe.keepingUpTo(limit);
        for (int at = 0; at < container.length; at += step) {
          probe.write(container, at, Math.min(step, container.length - at));
        }
        assertThat(probe.isContainer()).isTrue();
        assertThat(probe.size()).isEqualTo(container.length);
        assertThat(probe.takeArray()).as("limit %s, step %s", limit, step).isEqualTo(container);
      }
    }
    // The signature alone is no container.
    PayloadProbe shorter = PayloadProbe.keepingUpTo(PayloadProbe.KEEP_NOTHING);
    shorter.write(container, 0, signature.length);
    assertThat(shorter.isContainer()).isFalse();
    assertThat(shorter.isKept()).isFalse();
    container[3]++;
    PayloadProbe other = PayloadProbe.keepingUpTo(PayloadProbe.KEEP_NOTHING);
    other.write(container, 0, container.length);
    assertThat(other.isContainer()).isFalse();
    assertThat(other.isKept()).isFalse();
  }

  @Test
  @DisplayName("nothing is held before the first byte, and a length that fills its blocks is whole")
  void emptyAndExactBlocks() {
    assertThat(ByteBlocks.scannable().scanned()).isEmpty();
    byte[] payload = random(600_000);
    int[] edges = new int[8];
    int count = 0;
    // Blocks as they grow: 8 KiB, then as much as is there, up to the largest.
    for (int edge = 8 * 1024; edge <= payload.length && count < edges.length;
        edge += Math.min(edge, 256 * 1024 - 64)) {
      edges[count++] = edge;
    }
    assertThat(count).isGreaterThan(5);
    for (int edge : Arrays.copyOf(edges, count)) {
      for (int length = edge - 1; length <= edge + 1; length++) {
        ByteBlocks blocks = ByteBlocks.unscanned();
        blocks.write(payload, 0, length);
        assertThat(Arrays.equals(blocks.take(), Arrays.copyOf(payload, length))).isTrue();
      }
    }
  }

  @Test
  @DisplayName("the head is right however the bytes arrive, and short when they are few")
  void headAcrossWrites() {
    byte[] payload = random(40);
    PayloadProbe probe = PayloadProbe.keepingUpTo(PayloadProbe.KEEP_NOTHING);
    assertThat(probe.head()).isEmpty();
    probe.write(payload, 0, 5);
    assertThat(probe.head()).isEqualTo(Arrays.copyOf(payload, 5));
    probe.write(payload[5]);
    probe.write(payload, 6, 34);
    assertThat(probe.head()).isEqualTo(Arrays.copyOf(payload, PayloadProbe.HEAD_LENGTH));
  }

  @Test
  @DisplayName("blocks give back what was written, scanned or not, in one array or shared")
  void blocksKeepEveryByte() {
    byte[] payload = random(1_300_000);
    for (int step : new int[] {1, 8 * 1024, 100_000, payload.length}) {
      for (int scanned : new int[] {0, 20_000, payload.length}) {
        ByteBlocks blocks = ByteBlocks.scannable();
        int at = 0;
        while (at < payload.length) {
          if (at >= scanned) {
            blocks.endScannable();
          } else {
            assertThat(Arrays.equals(blocks.scanned(), 0, at, payload, 0, at)).isTrue();
          }
          int count = Math.min(step == 1 && at > 0 ? 50_000 : step, payload.length - at);
          blocks.write(payload, at, count);
          at += count;
        }
        assertThat(blocks.length()).isEqualTo(payload.length);
        assertThat(blocks.take()).isEqualTo(payload);
        assertThat(blocks.length()).isZero();

        ByteBlocks shared = ByteBlocks.unscanned();
        for (int from = 0; from < payload.length; from += Math.max(step, 5_000)) {
          shared.write(payload, from, Math.min(Math.max(step, 5_000), payload.length - from));
        }
        assertThat(shared.takeByteString()).isEqualTo(ByteString.copyFrom(payload));
        assertThat(shared.length()).isZero();
      }
    }
  }

  @Test
  @DisplayName("scanning after the scan was ended is a mistake that is reported")
  void endedScanIsRefused() {
    ByteBlocks blocks = ByteBlocks.scannable();
    blocks.endScannable();
    assertThatThrownBy(blocks::scanned).isInstanceOf(IllegalStateException.class);
  }

  /** Lists attachments and warnings; nothing here has a body worth keeping. */
  private static final class Listing implements ParseSink {
    private final List<Attachment> attachments = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    @Override
    public void info(EmailInfo info) {}

    @Override
    public void bodyPart(BodyPart part) {}

    @Override
    public void attachment(Attachment attachment) {
      attachments.add(attachment);
    }

    @Override
    public void warn(String warning) {
      warnings.add(warning);
    }

    @Override
    public void encrypted() {}
  }

  private static Listing parse(String encoding, String body, boolean bytes, long cap) {
    String message = "From: a@example.com\r\nMIME-Version: 1.0\r\n"
        + "Content-Type: application/octet-stream; name=\"a.bin\"\r\n"
        + "Content-Disposition: attachment; filename=\"a.bin\"\r\n"
        + "Content-Transfer-Encoding: " + encoding + "\r\n\r\n" + body;
    Listing sink = new Listing();
    EmlParser.parse(message.getBytes(StandardCharsets.ISO_8859_1),
        new ParseOptions("probe", "", "", true, bytes, cap), sink);
    return sink;
  }

  @Test
  @DisplayName("an attachment over the cap is measured, warned about and sent without bytes")
  void overTheCap() {
    String body = Base64.getMimeEncoder().encodeToString(random(1000));
    Attachment fits = parse("base64", body, true, 1000).attachments.getFirst();
    assertThat(fits.getData()).isEqualTo(ByteString.copyFrom(random(1000)));

    Listing over = parse("base64", body, true, 999);
    assertThat(over.attachments.getFirst().getSizeBytes()).isEqualTo(1000);
    assertThat(over.attachments.getFirst().getData().isEmpty()).isTrue();
    assertThat(over.warnings).anyMatch(warning ->
        warning.contains("(1000 bytes) exceeds the per-attachment cap"));
  }

  @Test
  @DisplayName("bytes above 127 in damaged base64 are skipped like any other stray byte")
  void strayHighBytes() {
    String body = "QU\u00e9JD\u00e4REU"; // "ABCDE", and its last group is cut short.
    Listing listing = parse("base64", body, true, 1000);
    assertThat(listing.attachments.getFirst().getData().toStringUtf8()).isEqualTo("ABCDE");
    assertThat(listing.warnings).anyMatch(warning -> warning.contains("damaged base64"));
  }

  @Test
  @DisplayName("damaged uuencoding keeps each decoded byte once, though it is read twice")
  void damagedUuencoding() {
    // "Cat" on every line, more of it than is copied in one go; the end line
    // is missing, which only the strict pass minds, and only once it is there.
    int lines = 20_000;
    String text = "Cat".repeat(lines);
    String body = "begin 644 a.bin\r\n" + "#0V%T\r\n".repeat(lines);
    Listing damaged = parse("x-uuencode", body, true, 100_000);
    assertThat(damaged.attachments.getFirst().getSizeBytes()).isEqualTo(text.length());
    assertThat(damaged.attachments.getFirst().getData().toStringUtf8()).isEqualTo(text);
    assertThat(damaged.warnings).anyMatch(warning -> warning.contains("damaged uuencoding")
        && warning.contains("kept the " + text.length() + " bytes"));

    Listing sound = parse("x-uuencode", body + "`\r\nend\r\n", true, 100_000);
    assertThat(sound.attachments.getFirst().getData().toStringUtf8()).isEqualTo(text);
    assertThat(sound.warnings).noneMatch(warning -> warning.contains("uuencoding"));
  }

  @Test
  @DisplayName("a container that cannot be unpacked keeps its bytes, and its damage is told once")
  void unreadableContainer() {
    byte[] payload = random(900);
    byte[] signature = {0x78, (byte) 0x9F, 0x3E, 0x22};
    System.arraycopy(signature, 0, payload, 0, signature.length);
    String body = Base64.getEncoder().encodeToString(payload);

    Attachment kept = parse("base64", body, true, 1000).attachments.getFirst();
    assertThat(kept.getData()).isEqualTo(ByteString.copyFrom(payload));

    // Cut mid-group, and nobody asked for the bytes.
    Listing cut = parse("base64", body.substring(0, body.length() - 2), false, 1000);
    assertThat(cut.attachments.getFirst().getSizeBytes()).isEqualTo(898);
    assertThat(cut.attachments.getFirst().getData().isEmpty()).isTrue();
    assertThat(cut.warnings).filteredOn(warning -> warning.contains("damaged base64")).hasSize(1);
    assertThat(cut.warnings).anyMatch(warning -> warning.contains("could not be unpacked"));
  }

  @Test
  @DisplayName("an unknown transfer encoding is measured undecoded")
  void unknownEncoding() {
    Listing listing = parse("x-nobody-knows", "raw bytes", false, 1000);
    assertThat(listing.attachments.getFirst().getSizeBytes()).isEqualTo(9);
    assertThat(listing.warnings).anyMatch(warning -> warning.contains("kept the 9 bytes"));
  }
}
