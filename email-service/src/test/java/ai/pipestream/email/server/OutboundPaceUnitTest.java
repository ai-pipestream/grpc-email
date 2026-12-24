package ai.pipestream.email.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** How long a parse waits for the client to take what it was sent. */
class OutboundPaceUnitTest {

  private static final Duration IDLE = Duration.ofMillis(50);

  private final AtomicBoolean ready = new AtomicBoolean();
  private final OutboundPace pace = new OutboundPace(ready::get, () -> false, IDLE);

  private long waitedInVain() {
    long start = System.nanoTime();
    assertThatThrownBy(pace::awaitRoom).hasMessageContaining("DEADLINE_EXCEEDED");
    return Duration.ofNanos(System.nanoTime() - start).toMillis();
  }

  @Test
  @DisplayName("the time grows with what was sent, so a slow line may take a large event")
  void theTimeGrowsWithTheBytes() {
    pace.sent(OutboundPace.SLOWEST_BYTES_PER_SECOND / 2);
    pace.sent(OutboundPace.SLOWEST_BYTES_PER_SECOND / 2);
    assertThat(waitedInVain()).isGreaterThanOrEqualTo(1050);
  }

  @Test
  @DisplayName("what the client has taken no longer counts")
  void takenBytesNoLongerCount() {
    // An hour, had it still to be waited for.
    pace.sent(3600 * OutboundPace.SLOWEST_BYTES_PER_SECOND);
    ready.set(true);
    pace.awaitRoom();
    ready.set(false);
    assertThat(waitedInVain()).isBetween(50L, 60_000L);
  }
}
