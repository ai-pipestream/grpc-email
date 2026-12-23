package ai.pipestream.email;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.Charset;
import org.junit.jupiter.api.Test;

/** Each Gradle test task runs under the default charset it names, or the
 * second run of the suite would prove nothing. */
class DefaultCharsetTest {

  @Test
  void theDefaultCharsetIsTheOneTheTaskSets() {
    assertThat(Charset.defaultCharset().name())
        .isEqualTo(System.getProperty("test.expectedDefaultCharset"));
  }
}
