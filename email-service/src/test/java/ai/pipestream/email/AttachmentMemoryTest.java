package ai.pipestream.email;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What one parse may cost in heap, measured the only way that cannot be
 * argued with: {@link SmallHeapParse} in a JVM that has no more than that. The
 * message is about 62 MiB and its one attachment decodes to 45 MiB.
 */
class AttachmentMemoryTest {

  @TempDir
  private Path directory;

  @Test
  @DisplayName("listing a 45 MiB attachment does not decode it into memory")
  void attachmentIsMeasuredWithoutBeingHeld() throws Exception {
    assertThat(run("96m", "parser"))
        .containsExactly("attachment large.pdf " + SmallHeapParse.ATTACHMENT_BYTES + " 0");
  }

  @Test
  @DisplayName("nor does listing one whose base64 is cut short")
  void damagedAttachmentIsMeasuredWithoutBeingHeld() throws Exception {
    // The cut group of two characters still determines one of its three bytes.
    int decodable = SmallHeapParse.ATTACHMENT_BYTES - 2;
    List<String> lines = run("96m", "parser-damaged");
    assertThat(lines).hasSize(2);
    assertThat(lines.get(0)).isEqualTo("attachment large.pdf " + decodable + " 0");
    assertThat(lines.get(1))
        .contains("damaged base64").contains("kept the " + decodable + " bytes");
  }

  @Test
  @DisplayName("an upload is never held more than twice")
  void uploadIsNotGrownByDoubling() throws Exception {
    assertThat(run("160m", "service"))
        .containsExactly("attachment large.pdf " + SmallHeapParse.ATTACHMENT_BYTES + " 0");
  }

  @Test
  @DisplayName("small attachments the caller keeps do not keep something large with them")
  void keptBytesKeepNothingElse() throws Exception {
    assertThat(run("64m", "many-small")).containsExactly("10000 attachments, 200000 bytes");
    int each = TnefFixtures.ORDER_BYTES.length + TnefFixtures.SEAL_BYTES.length;
    assertThat(run("96m", "slices")).containsExactly("40 attachments, " + 20 * each + " bytes");
  }

  /** What the program printed; it must have ended well. */
  private List<String> run(String heap, String mode) throws IOException, InterruptedException {
    Path output = directory.resolve(mode + ".txt");
    ProcessBuilder program = new ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-Xmx" + heap, "-XX:+UseG1GC",
        "-cp", System.getProperty("java.class.path"),
        SmallHeapParse.class.getName(), mode)
        .redirectErrorStream(true)
        .redirectOutput(output.toFile());
    // With one of these set, the JVM says so in its output, and it could be a heap size.
    program.environment().keySet().removeAll(
        List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"));
    Process process = program.start();
    try {
      assertThat(process.waitFor(120, TimeUnit.SECONDS)).as("the parse ends").isTrue();
    } finally {
      process.destroyForcibly();
    }
    String printed = Files.readString(output, StandardCharsets.UTF_8);
    assertThat(process.exitValue()).as(printed).isZero();
    return printed.lines().toList();
  }
}
