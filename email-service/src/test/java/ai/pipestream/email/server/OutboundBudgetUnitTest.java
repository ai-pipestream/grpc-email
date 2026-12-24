package ai.pipestream.email.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.email.parse.ParseCancelledException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Who gets room for its events, and how long a call waits for it. */
@Timeout(60)
class OutboundBudgetUnitTest {

  private static final long MIB = 1 << 20;
  private static final Duration IDLE = Duration.ofMillis(100);

  private final OutboundBudget budget = new OutboundBudget(8 * MIB);

  private static long refusedAfter(OutboundBudget.Share share, long bytes) {
    long start = System.nanoTime();
    assertThatThrownBy(() -> share.await(bytes)).hasMessageContaining("RESOURCE_EXHAUSTED");
    return Duration.ofNanos(System.nanoTime() - start).toMillis();
  }

  @Test
  @DisplayName("a client that does not keep up gets three quarters, one that does gets the rest")
  void theLastQuarterIsForClientsThatKeepUp() {
    OutboundBudget.Share behind = budget.new Share(() -> false, IDLE);
    behind.await(6 * MIB);
    refusedAfter(behind, 1);
    OutboundBudget.Share keepsUp = budget.new Share(() -> true, IDLE);
    keepsUp.await(2 * MIB);
    assertThat(budget.used()).isEqualTo(8 * MIB);
    // Its client has taken all but the last MiB of that.
    keepsUp.await(MIB);
    assertThat(budget.used()).isEqualTo(8 * MIB);
    refusedAfter(budget.new Share(() -> true, IDLE), 1);
  }

  @Test
  @DisplayName("an event larger than the budget goes out when nothing else is waiting")
  void anEventLargerThanTheBudget() {
    OutboundBudget.Share alone = budget.new Share(() -> true, IDLE);
    alone.await(20 * MIB);
    OutboundBudget.Share other = budget.new Share(() -> true, IDLE);
    refusedAfter(other, 20 * MIB);
    alone.end();
    other.await(20 * MIB);
    assertThat(budget.used()).isEqualTo(20 * MIB);
  }

  @Test
  @DisplayName("the time to wait is one sum for the call, and grows with what its client takes")
  void theTimeToWaitIsOneSum() {
    AtomicBoolean ready = new AtomicBoolean();
    OutboundBudget.Share other = budget.new Share(() -> false, IDLE);
    other.await(6 * MIB);
    OutboundBudget.Share share = budget.new Share(ready::get, IDLE);
    share.add(MIB);
    // The idle time, and a second for the MiB.
    assertThat(refusedAfter(share, 1)).isBetween(1050L, 30_000L);
    // A client that takes a few bytes now and then gets no new wait for them.
    share.add(1);
    ready.set(true);
    share.readyAgain();
    ready.set(false);
    assertThat(refusedAfter(share, 1)).isLessThan(1000);
    // One that has taken another MiB gets a second for it.
    share.add(MIB);
    ready.set(true);
    share.readyAgain();
    ready.set(false);
    assertThat(refusedAfter(share, 1)).isBetween(500L, 30_000L);
  }

  @Test
  @DisplayName("room that another call gives back ends the wait")
  void roomFromAnotherCallEndsTheWait() throws Exception {
    OutboundBudget.Share other = budget.new Share(() -> false, IDLE);
    other.await(6 * MIB);
    OutboundBudget.Share share = budget.new Share(() -> false, Duration.ofMinutes(10));
    CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> share.await(MIB));
    Thread.sleep(200);
    assertThat(waiting).isNotDone();
    other.end();
    waiting.get(10, TimeUnit.SECONDS);
    assertThat(budget.used()).isEqualTo(MIB);
  }

  @Test
  @DisplayName("a call that is over ends its wait and counts nothing more")
  void aCallThatIsOver() throws Exception {
    OutboundBudget.Share share = budget.new Share(() -> false, Duration.ofMinutes(10));
    share.await(6 * MIB);
    CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> share.await(MIB));
    Thread.sleep(200);
    share.end();
    assertThatThrownBy(() -> waiting.get(10, TimeUnit.SECONDS))
        .hasCauseInstanceOf(ParseCancelledException.class);
    share.add(MIB);
    share.end();
    assertThat(budget.used()).isZero();
  }
}
