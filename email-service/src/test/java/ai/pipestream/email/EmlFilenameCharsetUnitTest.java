package ai.pipestream.email;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * An attachment's name in the RFC 2231 forms that leave out the charset.
 * Jakarta Mail reads those with the JVM's default charset, so the same
 * message had two names on two servers. The suite runs under two defaults,
 * and every name here must be the same in both.
 */
class EmlFilenameCharsetUnitTest {

  private static final String GERMAN = "Grüße.pdf";

  /** A text body and a PDF attachment whose two headers end in these parameters. */
  private static RecordingSink parse(String typeParameters, String dispositionParameters) {
    // One char per byte, so a raw 8-bit byte can be written as a char.
    RecordingSink parsed = RecordingSink.eml(("From: sender@example.com\r\n"
        + "Subject: names\r\n"
        + "MIME-Version: 1.0\r\n"
        + "Content-Type: multipart/mixed; boundary=b1\r\n"
        + "\r\n"
        + "--b1\r\n"
        + "Content-Type: text/plain\r\n"
        + "\r\n"
        + "See the attachment.\r\n"
        + "--b1\r\n"
        + "Content-Type: application/pdf" + typeParameters + "\r\n"
        + "Content-Disposition: attachment" + dispositionParameters + "\r\n"
        + "\r\n"
        + "%PDF-1.4\r\n"
        + "--b1--\r\n").getBytes(StandardCharsets.ISO_8859_1));
    assertThat(parsed.attachments).hasSize(1);
    return parsed;
  }

  private static String name(RecordingSink parsed) {
    return parsed.attachments.get(0).getFilename();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "; filename*=''Gr%C3%BC%C3%9Fe.pdf",
      "; filename*='de'Gr%c3%bc%c3%9fe.pdf",
      "; FileName*=\"''Gr%C3%BC%C3%9Fe.pdf\"",
      "; filename*=Gr%C3%BC%C3%9Fe.pdf",
      "; filename*0*=''Gr%C3%BC%C3; filename*1*=%9Fe; filename*2=.pdf",
      "; filename*1*=%BC%C3%9Fe.pdf; filename*0*=''Gr%C3",
      "; filename*0=Gr; filename*1*=%C3%BC%C3%9Fe.pdf",
      "; filename*0=\"Gr\u00c3\u00bc\"; filename*1=\"\u00c3\u009fe.pdf\"",
  })
  void utf8NameWithoutACharset_isReadAsUtf8AndReported(String parameters) {
    RecordingSink parsed = parse("", parameters);
    assertThat(name(parsed)).isEqualTo(GERMAN);
    assertThat(parsed.warnings).singleElement().asString()
        .contains("part 1.2's filename declared no charset").contains("read as utf-8");
  }

  @Test
  void latin1NameWithoutACharset_keepsItsLetters() {
    RecordingSink parsed = parse("", "; filename*=''Gr%FC%DFe.pdf");
    assertThat(name(parsed)).isEqualTo(GERMAN);
    assertThat(parsed.warnings).singleElement().asString().contains("read as windows-1252");
  }

  @Test
  void contentTypeNameWithoutACharset_isReadTheSameWay() {
    RecordingSink parsed = parse("; name*=''Gr%C3%BC%C3%9Fe.pdf", "");
    assertThat(name(parsed)).isEqualTo(GERMAN);
    assertThat(parsed.warnings).hasSize(1);
  }

  // --- what already worked must not change -----------------------------------

  @Test
  void aNamedCharsetIsUsed() {
    RecordingSink parsed = parse("", "; filename*=iso-8859-1''Gr%FC%DFe.pdf");
    assertThat(name(parsed)).isEqualTo(GERMAN);
    assertThat(parsed.warnings).isEmpty();
  }

  @Test
  void aNamedCharsetCoversEverySegment() {
    RecordingSink parsed = parse("", "; filename*0*=utf-8''Gr%C3%BC%C3; filename*1*=%9Fe.pdf");
    assertThat(name(parsed)).isEqualTo(GERMAN);
    assertThat(parsed.warnings).isEmpty();
  }

  @Test
  void asciiSegmentsNeedNoCharset() {
    RecordingSink parsed = parse("", "; filename*0=\"annual \"; filename*1=\"50%25.pdf\"");
    assertThat(name(parsed)).isEqualTo("annual 50%25.pdf");
    assertThat(parsed.warnings).isEmpty();
  }

  @Test
  void theDispositionNameWinsOverTheContentTypeName() {
    RecordingSink parsed = parse("; name*=''Gr%C3%BC%C3%9Fe.pdf", "; filename=plain.pdf");
    assertThat(name(parsed)).isEqualTo("plain.pdf");
    assertThat(parsed.warnings).isEmpty();
  }

  @Test
  void aPercentSignThatEncodesNothingStays() {
    RecordingSink parsed = parse("", "; filename*=''%C3%BC%25%zz%4");
    assertThat(name(parsed)).isEqualTo("\u00fc%%zz%4");
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "; filename*=''",
      "; filename*=",
      "; filename*=\"\"",
      "; filename*=''%20",
      "; filename*0=\"\"",
  })
  void anEmptyEncodedNameDoesNotHideTheOtherName(String parameters) {
    RecordingSink parsed = parse("; name=\"report.pdf\"", parameters);
    assertThat(name(parsed)).isEqualTo("report.pdf");
    assertThat(parsed.warnings).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "; filename*0=\"annual \"; filename*1=\"report.pdf\" (final)",
      "; filename*0=\"annual \" (one; two); filename*1=\"report.pdf\"",
      "; filename*=''annual%20report.pdf (final)",
  })
  void commentsAreNotPartOfAnAsciiName(String parameters) {
    RecordingSink parsed = parse("", parameters);
    assertThat(name(parsed)).isEqualTo("annual report.pdf");
    assertThat(parsed.warnings).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "; filename*=''Gr%C3%BC%C3%9Fe.pdf (final)",
      "; (a \\) b; (nested)) filename*=''Gr%C3%BC%C3%9Fe.pdf",
      "; filename*0*=''Gr%C3%BC (one; two); filename*1*=%C3%9Fe.pdf",
  })
  void commentsAreNotPartOfAnEncodedName(String parameters) {
    RecordingSink parsed = parse("", parameters);
    assertThat(name(parsed)).isEqualTo(GERMAN);
    assertThat(parsed.warnings).hasSize(1);
  }

  @Test
  void parenthesesInsideQuotesAreNotAComment() {
    RecordingSink parsed = parse("", "; filename*0*=''Gr%C3%BC%C3%9Fe; filename*1=\" (1).pdf\"");
    assertThat(name(parsed)).isEqualTo("Gr\u00fc\u00dfe (1).pdf");
  }

  @Test
  void aCommentBeforeThePlainNameDoesNotHideIt() {
    RecordingSink parsed = parse("; name*=''Gr%C3%BC%C3%9Fe.pdf", "; (c) filename=plain.pdf");
    assertThat(name(parsed)).isEqualTo("plain.pdf");
    assertThat(parsed.warnings).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "; filename=\"report (1).pdf\"; filename*=''r%C3%A9port%20(1).pdf",
      "; filename=\"report (1).pdf\"; filename*=''r%C3%A9port%20(1.pdf",
      "; filename=\"report (1).pdf\"; filename*=''r%C3%A9port (1).pdf",
      "; filename=\"report (1).pdf\"; filename*0*=''r%C3%A9; filename*1*=port%20(1).pdf",
  })
  void aHeaderJakartaMailRefusesKeepsItsPlainName(String parameters) {
    RecordingSink parsed = parse("", parameters);
    assertThat(name(parsed)).isEqualTo("report (1).pdf");
    assertThat(parsed.warnings).isEmpty();
  }

  @Test
  void anUnclosedCommentDoesNotHideThePlainName() {
    RecordingSink parsed = parse("; name*=''Gr%C3%BC%C3%9Fe.pdf", " (oops; filename=plain.pdf");
    assertThat(name(parsed)).isEqualTo("plain.pdf");
  }

  @Test
  void aSignIsNotAHexDigit() {
    RecordingSink parsed = parse("", "; filename*=''50%-2024.pdf");
    assertThat(name(parsed)).isEqualTo("50%-2024.pdf");
    assertThat(parsed.warnings).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "; filename*=''old.pdf; filename*=''Gr%C3%BC%C3%9Fe.pdf",
      "; filename*=utf-8''old.pdf; filename*=''Gr%C3%BC%C3%9Fe.pdf",
      "; filename*=''%C3%A9.pdf; filename*=utf-8''Gr%C3%BC%C3%9Fe.pdf",
      "; filename=old.pdf; filename*=''Gr%C3%BC%C3%9Fe.pdf",
      "; filename*=''%C3%A9.pdf; filename=\"=?utf-8?q?Gr=C3=BC=C3=9Fe.pdf?=\"",
      "; filename*0*=''%C3%A9; filename*0*=''Gr%C3%BC; filename*1*=%C3%9Fe.pdf",
      "; filename*0*=''Gr%C3%BC; filename*1*=%C3%9Fe.pdf; filename*=''%C3%A9.pdf",
  })
  void theLastOfSeveralNamesWinsAndSegmentsWinOverAll(String parameters) {
    assertThat(name(parse("", parameters))).isEqualTo(GERMAN);
  }

  @Test
  void aNameOfOnlySpacesDoesNotHideTheOtherName() {
    RecordingSink parsed = parse("; name=\"report.pdf\"", "; filename*=''%E3%80%80");
    assertThat(name(parsed)).isEqualTo("report.pdf");
  }
}
