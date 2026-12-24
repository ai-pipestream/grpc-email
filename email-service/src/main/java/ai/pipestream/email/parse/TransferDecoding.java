package ai.pipestream.email.parse;

import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.eclipse.angus.mail.util.UUDecoderStream;

/**
 * Content-Transfer-Encoding decoding for a part that Jakarta Mail's strict
 * decoders refused.
 *
 * <p>Jakarta Mail can tolerate a damaged base64 or uuencoded body, or an
 * encoding it has never heard of, but only through JVM-wide System
 * properties ({@code mail.mime.base64.ignoreerrors},
 * {@code mail.mime.uudecode.ignoreerrors},
 * {@code mail.mime.ignoreunknownencoding}), the last of them frozen the
 * first time {@code MimeUtility} loads. Setting them on a {@code Session}
 * changes nothing. Setting them globally would also hide the damage, because
 * a tolerant decoder drops a bad tail without a word. So the strict decoders
 * run first, and only a part they refuse comes here, where the same
 * tolerance is applied to that one part and the caller learns what was
 * repaired. Nothing is invented: a base64 group cut short yields only the
 * bytes its characters fully determine.
 */
final class TransferDecoding {

  /** Base64 alphabet value per byte; {@link #NOT_BASE64} or {@link #PAD} otherwise. */
  private static final byte[] BASE64_VALUES = base64Values();
  private static final byte NOT_BASE64 = -1;
  private static final byte PAD = -2;

  private static final int BUFFER = 16 * 1024;
  private static final Set<String> UUENCODE = Set.of("uuencode", "x-uuencode", "x-uue");

  private TransferDecoding() {}

  private static byte[] base64Values() {
    byte[] values = new byte[256];
    Arrays.fill(values, NOT_BASE64);
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    for (int index = 0; index < alphabet.length(); index++) {
      values[alphabet.charAt(index)] = (byte) index;
    }
    values['='] = PAD;
    return values;
  }

  /**
   * Decodes the part's raw content with tolerant decoders, writing as much of
   * the payload as survived to {@code out} as it is decoded.
   *
   * @return what was wrong with the encoding; empty when the encoding itself
   *     was sound (the strict failure lay elsewhere, for example in the
   *     charset)
   * @throws MessagingException when the part has no raw content to read
   * @throws IOException when the raw content cannot be read at all
   */
  static Optional<String> recover(Part part, OutputStream out)
      throws MessagingException, IOException {
    String encoding = encoding(part);
    if (UUENCODE.contains(encoding)) {
      return uudecode(part, out);
    }
    try (InputStream raw = rawStream(part)) {
      return switch (encoding) {
        case "", "7bit", "8bit", "binary" -> {
          raw.transferTo(out);
          yield Optional.empty();
        }
        case "base64" -> base64(raw, out);
        case "quoted-printable" -> quotedPrintable(raw, out);
        default -> {
          raw.transferTo(out);
          yield Optional.of("unknown Content-Transfer-Encoding '" + encoding
              + "'; the bytes were kept undecoded");
        }
      };
    }
  }

  /**
   * Base64 decoding for a stream the strict decoder refused: line breaks and
   * stray bytes are skipped (as the strict decoder skips them too), every
   * complete group of four characters decodes, a group cut short by the end
   * of the data or by padding yields the one or two bytes its characters
   * determine, and data that resumes after padding (two encoded runs pasted
   * together) decodes as the second run it is.
   */
  private static Optional<String> base64(InputStream encoded, OutputStream out)
      throws IOException {
    byte[] in = new byte[BUFFER];
    // Fewer bytes come out than characters go in; three more characters can
    // be held over from the read before.
    byte[] decoded = new byte[BUFFER + 3];
    int bits = 0;
    int held = 0;
    boolean inPadding = false;
    boolean strayPadding = false;
    boolean resumed = false;
    boolean dangling = false;
    for (int read = encoded.read(in); read >= 0; read = encoded.read(in)) {
      int filled = 0;
      for (int index = 0; index < read; index++) {
        int value = BASE64_VALUES[in[index] & 0xFF];
        if (value == PAD) {
          if (held == 0 && !inPadding) {
            strayPadding = true;
          }
          dangling |= held == 1;
          filled = putPartial(decoded, filled, bits, held);
          bits = 0;
          held = 0;
          inPadding = true;
          continue;
        }
        if (value == NOT_BASE64) {
          continue;
        }
        if (inPadding) {
          resumed = true;
          inPadding = false;
        }
        bits = (bits << 6) | value;
        if (++held == 4) {
          decoded[filled++] = (byte) (bits >> 16);
          decoded[filled++] = (byte) (bits >> 8);
          decoded[filled++] = (byte) bits;
          bits = 0;
          held = 0;
        }
      }
      out.write(decoded, 0, filled);
    }
    boolean truncated = held > 1;
    dangling |= held == 1;
    out.write(decoded, 0, putPartial(decoded, 0, bits, held));

    List<String> damage = new ArrayList<>();
    if (truncated) {
      damage.add("the data ends partway through a group of four characters");
    }
    if (dangling) {
      damage.add("a lone character that cannot form a byte was dropped");
    }
    if (strayPadding) {
      damage.add("a padding character stands where data was expected");
    }
    if (resumed) {
      damage.add("data resumes after padding");
    }
    return damage.isEmpty()
        ? Optional.empty()
        : Optional.of("damaged base64 (" + String.join("; ", damage) + ")");
  }

  /**
   * Puts the bytes a group of two or three base64 characters fully determines
   * at {@code at}, and returns the index after them.
   */
  private static int putPartial(byte[] decoded, int at, int bits, int held) {
    int next = at;
    if (held == 2) {
      decoded[next++] = (byte) (bits >> 4);
    } else if (held == 3) {
      decoded[next++] = (byte) (bits >> 10);
      decoded[next++] = (byte) (bits >> 2);
    }
    return next;
  }

  /** Quoted-printable never fails strictly: Jakarta Mail's decoder keeps a bad escape as is. */
  private static Optional<String> quotedPrintable(InputStream raw, OutputStream out)
      throws MessagingException, IOException {
    try (InputStream decoded = MimeUtility.decode(raw, "quoted-printable")) {
      decoded.transferTo(out);
      return Optional.empty();
    }
  }

  /**
   * uudecode strictly first, so a sound body is reported as sound, then with
   * Jakarta Mail's own tolerance (the per-stream form of
   * {@code mail.mime.uudecode.ignoreerrors} and
   * {@code mail.mime.uudecode.ignoremissingbeginend}). The strict pass only
   * looks: what it decoded before it failed must not reach {@code out}.
   */
  private static Optional<String> uudecode(Part part, OutputStream out)
      throws MessagingException, IOException {
    Optional<String> damage = Optional.empty();
    try (InputStream strict = new UUDecoderStream(rawStream(part), false, false)) {
      strict.transferTo(OutputStream.nullOutputStream());
    } catch (IOException malformed) {
      damage = Optional.of("damaged uuencoding (" + malformed.getMessage() + ")");
    }
    boolean tolerate = damage.isPresent();
    try (InputStream decoded = new UUDecoderStream(rawStream(part), tolerate, tolerate)) {
      decoded.transferTo(out);
    }
    return damage;
  }

  /** The declared transfer encoding, lowercased, or empty when none was declared. */
  private static String encoding(Part part) throws MessagingException {
    String declared = part instanceof MimeBodyPart body ? body.getEncoding()
        : part instanceof MimeMessage message ? message.getEncoding()
        : null;
    return declared == null ? "" : declared.trim().toLowerCase(Locale.ROOT);
  }

  /** The part's content exactly as transmitted, before any transfer decoding. */
  private static InputStream rawStream(Part part) throws MessagingException {
    if (part instanceof MimeBodyPart body) {
      return body.getRawInputStream();
    }
    if (part instanceof MimeMessage message) {
      return message.getRawInputStream();
    }
    throw new MessagingException("part has no raw content stream: " + part.getClass().getName());
  }
}
