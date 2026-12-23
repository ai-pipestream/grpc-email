package ai.pipestream.email.parse;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The parameters of a structured header, split the way Jakarta Mail splits
 * them under {@code mail.mime.parameters.strict=false}: a value runs to the
 * next semicolon outside quotes, so {@code filename=my report.pdf} survives.
 *
 * <p>It exists for the two cases Jakarta Mail cannot be asked: a header its
 * strict grammar refuses, and an RFC 2231 value that does not name its
 * charset, which it decodes with the default charset of the JVM.
 */
final class HeaderParameters {

  private final Map<String, String> values = new HashMap<>();

  private HeaderParameters() {}

  static HeaderParameters of(String header) {
    HeaderParameters parameters = new HeaderParameters();
    String unfolded = HeaderFolding.unfold(header);
    int start = 0;
    boolean first = true;
    while (start <= unfolded.length()) {
      int end = start;
      boolean quoted = false;
      while (end < unfolded.length()) {
        char character = unfolded.charAt(end);
        if (character == '\\' && quoted && end + 1 < unfolded.length()) {
          end += 2;
          continue;
        }
        if (character == '"') {
          quoted = !quoted;
        } else if (character == ';' && !quoted) {
          break;
        }
        end++;
      }
      String segment = unfolded.substring(start, end);
      int equals = segment.indexOf('=');
      // The first segment is the type or disposition itself, never a parameter.
      if (!first && equals > 0) {
        parameters.values.putIfAbsent(
            segment.substring(0, equals).trim().toLowerCase(Locale.ROOT),
            unquote(segment.substring(equals + 1).trim()));
      }
      first = false;
      start = end + 1;
    }
    return parameters;
  }

  /**
   * The same with the header's comments left out, as RFC 2045 reads it.
   * {@link #of} keeps them: it reads headers that break the grammar, where
   * {@code filename=report (1).pdf} means what it says.
   */
  static HeaderParameters withoutComments(String header) {
    StringBuilder kept = new StringBuilder(header.length());
    boolean quoted = false;
    int depth = 0;
    for (int index = 0; index < header.length(); index++) {
      char character = header.charAt(index);
      boolean escaped = character == '\\' && (quoted || depth > 0) && index + 1 < header.length();
      if (!escaped && character == '"' && depth == 0) {
        quoted = !quoted;
      } else if (!escaped && character == '(' && !quoted) {
        depth++;
      }
      if (depth == 0) {
        kept.append(character);
        if (escaped) {
          kept.append(header.charAt(index + 1));
        }
      } else if (!escaped && character == ')') {
        depth--;
      }
      if (escaped) {
        index++;
      }
    }
    return of(kept.toString());
  }

  /** The unquoted value of {@code name}, given in lower case, or empty when it is absent. */
  String get(String name) {
    return values.getOrDefault(name, "");
  }

  /** Whether {@code name} is there, whole or in RFC 2231's encoded or numbered forms. */
  boolean has(String name) {
    return values.containsKey(name)
        || values.containsKey(name + "*")
        || values.containsKey(name + "*0")
        || values.containsKey(name + "*0*");
  }

  /**
   * The bytes of {@code name} when it is written in a form of RFC 2231 and
   * names no charset for them; null when it names one or is a plain value.
   *
   * <p>The forms are {@code name*=''value}, the same without the quotes, and
   * numbered segments whose first one names no charset.
   */
  byte[] bytesWithoutCharset(String name) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    String whole = values.get(name + "*");
    if (whole != null) {
      return appendEncoded(whole, bytes) ? bytes.toByteArray() : null;
    }
    String encodedStart = values.get(name + "*0*");
    if (encodedStart != null) {
      if (!appendEncoded(encodedStart, bytes)) {
        return null;
      }
    } else {
      String plainStart = values.get(name + "*0");
      if (plainStart == null) {
        return null;
      }
      appendPlain(plainStart, bytes);
    }
    for (int segment = 1; ; segment++) {
      String encoded = values.get(name + "*" + segment + "*");
      String plain = values.get(name + "*" + segment);
      if (encoded != null) {
        appendPercentDecoded(encoded, bytes);
      } else if (plain != null) {
        appendPlain(plain, bytes);
      } else {
        return bytes.toByteArray();
      }
    }
  }

  /** Appends {@code charset'language'value}; false, with nothing appended, if it names a charset. */
  private static boolean appendEncoded(String value, ByteArrayOutputStream bytes) {
    int charsetEnd = value.indexOf('\'');
    int languageEnd = charsetEnd < 0 ? -1 : value.indexOf('\'', charsetEnd + 1);
    if (languageEnd >= 0 && charsetEnd > 0) {
      return false;
    }
    // Without both quotes there is no charset and no language, only the value.
    appendPercentDecoded(value.substring(languageEnd + 1), bytes);
    return true;
  }

  private static void appendPercentDecoded(String value, ByteArrayOutputStream bytes) {
    for (int index = 0; index < value.length(); index++) {
      char character = value.charAt(index);
      if (character == '%' && index + 2 < value.length()) {
        int high = Character.digit(value.charAt(index + 1), 16);
        int low = Character.digit(value.charAt(index + 2), 16);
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
  private static void appendPlain(String value, ByteArrayOutputStream bytes) {
    for (int index = 0; index < value.length(); index++) {
      bytes.write(value.charAt(index));
    }
  }

  private static String unquote(String value) {
    if (value.length() < 2 || value.charAt(0) != '"' || value.charAt(value.length() - 1) != '"') {
      return value;
    }
    StringBuilder unquoted = new StringBuilder(value.length());
    for (int index = 1; index < value.length() - 1; index++) {
      char character = value.charAt(index);
      if (character == '\\' && index + 1 < value.length() - 1) {
        character = value.charAt(++index);
      }
      unquoted.append(character);
    }
    return unquoted.toString();
  }
}
