package ai.pipestream.email.parse;

import jakarta.mail.internet.HeaderTokenizer;
import jakarta.mail.internet.ParseException;
import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * An attachment's name in the forms of RFC 2231: {@code name*=charset''value}
 * and the numbered segments {@code name*0}, {@code name*1*}. Jakarta Mail
 * reads these, but when they name no charset it decodes them with the default
 * charset of the JVM. This gives the bytes of such a name instead.
 *
 * <p>It picks the same value Jakarta Mail picks: the headers go through the
 * same tokenizer, the last of several values wins, and segments win over
 * both other forms. It is for headers Jakarta Mail has accepted.
 */
final class EncodedName {

  /** One value as written; {@code encoded} when its parameter name ends in an asterisk. */
  private record Value(String text, boolean encoded) {}

  private Value whole;
  private final Map<String, Value> segments = new HashMap<>();
  private boolean segmented;

  private EncodedName() {}

  /**
   * The bytes of the name Jakarta Mail takes from these two headers, or null
   * when that name is a plain one, says its charset, or does not exist.
   */
  static byte[] withoutCharset(String disposition, String contentType) {
    EncodedName name = read(disposition, "filename");
    if (name.isAbsent()) {
      name = read(contentType, "name");
    }
    return name.isAbsent() ? null : name.bytesWithoutCharset();
  }

  private static EncodedName read(String header, String wanted) {
    EncodedName name = new EncodedName();
    HeaderTokenizer tokens = new HeaderTokenizer(header, HeaderTokenizer.MIME);
    try {
      while (true) {
        HeaderTokenizer.Token token = tokens.next();
        if (token.getType() == HeaderTokenizer.Token.EOF) {
          return name;
        }
        if (token.getType() != ';') {
          continue;
        }
        String parameter = tokens.next().getValue();
        if (parameter == null) {
          return name; // a semicolon at the end
        }
        tokens.next(); // the equals sign
        name.put(parameter.toLowerCase(Locale.ENGLISH), tokens.next().getValue(), wanted);
      }
    } catch (ParseException refused) {
      // Jakarta Mail ignores a Content-Type it cannot read here, and so has no name from it.
      return new EncodedName();
    }
  }

  private void put(String parameter, String text, String wanted) {
    if (parameter.equals(wanted)) {
      whole = new Value(text, false);
    } else if (parameter.startsWith(wanted + "*")) {
      String form = parameter.substring(wanted.length() + 1);
      if (form.isEmpty()) {
        whole = new Value(text, true);
      } else {
        segmented = true;
        boolean encoded = form.endsWith("*");
        segments.put(encoded ? form.substring(0, form.length() - 1) : form, new Value(text, encoded));
      }
    }
  }

  private boolean isAbsent() {
    return segmented ? !segments.containsKey("0") : whole == null;
  }

  private byte[] bytesWithoutCharset() {
    Value first = segmented ? segments.get("0") : whole;
    if (!segmented && !first.encoded()) {
      return null;
    }
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    if (first.encoded()) {
      // charset'language'value. Without both quotes, all of it is the value.
      String text = first.text();
      int charsetEnd = text.indexOf('\'');
      int languageEnd = charsetEnd < 0 ? -1 : text.indexOf('\'', charsetEnd + 1);
      if (languageEnd > 0 && charsetEnd > 0) {
        return null;
      }
      appendDecoded(text.substring(languageEnd + 1), bytes);
    } else {
      appendPlain(first.text(), bytes);
    }
    if (segmented) {
      Value next;
      for (int number = 1; (next = segments.get(Integer.toString(number))) != null; number++) {
        if (next.encoded()) {
          appendDecoded(next.text(), bytes);
        } else {
          appendPlain(next.text(), bytes);
        }
      }
    }
    return bytes.toByteArray();
  }

  /** Appends {@code text} with its percent escapes decoded; one that is not hex stays. */
  private static void appendDecoded(String text, ByteArrayOutputStream bytes) {
    for (int index = 0; index < text.length(); index++) {
      char character = text.charAt(index);
      if (character == '%' && index + 2 < text.length()) {
        int high = Character.digit(text.charAt(index + 1), 16);
        int low = Character.digit(text.charAt(index + 2), 16);
        if (high >= 0 && low >= 0) {
          bytes.write(high << 4 | low);
          index += 2;
          continue;
        }
      }
      bytes.write(character);
    }
  }

  /** Jakarta Mail reads a header as one char per byte, so each char is a byte again here. */
  private static void appendPlain(String text, ByteArrayOutputStream bytes) {
    for (int index = 0; index < text.length(); index++) {
      bytes.write(text.charAt(index));
    }
  }
}
