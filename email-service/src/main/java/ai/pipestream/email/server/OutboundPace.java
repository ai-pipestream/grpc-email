package ai.pipestream.email.server;

import ai.pipestream.email.parse.ParseCancelledException;
import io.grpc.Status;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Keeps one parse from running ahead of the client that reads it. gRPC takes
 * every event it is handed and holds what the client has no room for, without
 * a bound, so the parse waits here until fewer than {@value #BYTES_AHEAD} bytes
 * are left.
 *
 * <p>The wait ends when the client takes the events, when the call is
 * cancelled, or when the client has taken too long. The transport only tells
 * when there is room again, not how much has left, so the time allowed
 * grows with what was sent: a client on a slow line may take an attachment of
 * many megabytes at {@value #SLOWEST_BYTES_PER_SECOND} bytes a second.
 */
final class OutboundPace {

  /**
   * How many bytes may wait for the client before the parse does. The parse
   * goes on decoding meanwhile, so a client that keeps up is not slowed.
   */
  static final int BYTES_AHEAD = 1 << 20;

  /** The slowest client that is waited for, however large the event. */
  static final long SLOWEST_BYTES_PER_SECOND = 64 * 1024;

  private final BooleanSupplier ready;
  private final BooleanSupplier cancelled;
  private final Duration idleTimeout;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  /** What was sent since the transport last had room. Parse thread only. */
  private long sent;

  /**
   * @param ready whether the transport has room for another event
   * @param cancelled whether the client has given up on the call
   * @param idleTimeout how long the client may take, beside the time for the
   *     bytes themselves
   */
  OutboundPace(BooleanSupplier ready, BooleanSupplier cancelled, Duration idleTimeout) {
    this.ready = ready;
    this.cancelled = cancelled;
    this.idleTimeout = idleTimeout;
  }

  /** Says that readiness or cancellation may have changed. */
  void changed() {
    lock.lock();
    try {
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /** Counts an event handed to the transport. */
  void sent(long bytes) {
    sent += bytes;
  }

  /**
   * Waits until the transport has room again.
   *
   * @throws ParseCancelledException when the call is cancelled
   * @throws io.grpc.StatusRuntimeException DEADLINE_EXCEEDED when the client
   *     takes too long
   */
  void awaitRoom() {
    lock.lock();
    try {
      long left = idleTimeout.toNanos()
          + TimeUnit.SECONDS.toNanos(1) / SLOWEST_BYTES_PER_SECOND * sent;
      while (true) {
        if (cancelled.getAsBoolean()) {
          throw new ParseCancelledException();
        }
        if (ready.getAsBoolean()) {
          sent = 0;
          return;
        }
        if (left <= 0) {
          throw Status.DEADLINE_EXCEEDED
              .withDescription("the client did not take " + sent + " bytes of events within "
                  + idleTimeout.toMillis() + " ms and a second for each "
                  + SLOWEST_BYTES_PER_SECOND + " bytes; a client that does not read may not"
                  + " hold a parse slot")
              .asRuntimeException();
        }
        left = changed.awaitNanos(left);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw Status.UNAVAILABLE.withDescription("server shutting down").asRuntimeException();
    } finally {
      lock.unlock();
    }
  }
}
