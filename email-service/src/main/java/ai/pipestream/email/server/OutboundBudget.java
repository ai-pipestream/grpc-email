package ai.pipestream.email.server;

import ai.pipestream.email.parse.ParseCancelledException;
import io.grpc.Status;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Bounds the events this process has sent and its clients have not taken.
 * gRPC takes every event it is handed and holds what a client has no room for,
 * without a bound, so all calls share one budget for it.
 *
 * <p>While there is room, a call finishes as fast as it can and gives its slot
 * back, however slowly its client reads. Only when the budget is used up does
 * a parse wait. The last quarter is for calls whose client keeps up, so that
 * clients that do not read cannot stop one that does.
 *
 * <p>What a call was sent counts until its client has taken it or the call is
 * over for gRPC, also after the server has ended it: an error status queues
 * behind the events and frees none of them. gRPC tells of no progress after
 * that, so what is left then counts until the client has taken all of it.
 */
final class OutboundBudget {

  /** Fewer unread bytes than this, and gRPC calls the client ready. */
  static final int READY_BYTES = 1 << 20;

  /** What a client has to take per second while others wait for the room. */
  static final long WAITED_BYTES_PER_SECOND = 1 << 20;

  private final long limit;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private long used;

  OutboundBudget(long limit) {
    this.limit = limit;
  }

  /** What is sent and not taken now. */
  long used() {
    lock.lock();
    try {
      return used;
    } finally {
      lock.unlock();
    }
  }

  /** One call's share. */
  final class Share {

    private final BooleanSupplier ready;
    private final Duration idleTimeout;
    /** Sent, and not known to be taken. */
    private long unread;
    private long taken;
    private long waitedNanos;
    private boolean over;

    /**
     * @param ready whether the transport holds less than {@link #READY_BYTES}
     *     for the client
     * @param idleTimeout how long the call may wait for room in all, beside the
     *     time its client has for what it was sent
     */
    Share(BooleanSupplier ready, Duration idleTimeout) {
      this.ready = ready;
      this.idleTimeout = idleTimeout;
    }

    /** Counts an event that is sent whether there is room or not. */
    void add(long bytes) {
      lock.lock();
      try {
        if (!over) {
          unread += bytes;
          used += bytes;
        }
      } finally {
        lock.unlock();
      }
    }

    /**
     * Counts an event about to be sent, once there is room for it.
     *
     * @throws ParseCancelledException when the call is over
     * @throws io.grpc.StatusRuntimeException RESOURCE_EXHAUSTED when no room
     *     comes in time
     */
    void await(long bytes) {
      lock.lock();
      try {
        while (true) {
          if (over) {
            throw new ParseCancelledException();
          }
          settle();
          if (fits(bytes)) {
            unread += bytes;
            used += bytes;
            return;
          }
          long left = idleTimeout.toNanos()
              + (taken + unread) * (TimeUnit.SECONDS.toNanos(1) / WAITED_BYTES_PER_SECOND)
              - waitedNanos;
          if (left <= 0) {
            throw Status.RESOURCE_EXHAUSTED
                .withDescription("the server holds " + used + " bytes of events that its clients"
                    + " have not taken, " + unread + " of them for this call, and may hold "
                    + limit + "; read all open calls at the same time, or retry later")
                .asRuntimeException();
          }
          long start = System.nanoTime();
          changed.awaitNanos(left);
          waitedNanos += System.nanoTime() - start;
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw Status.UNAVAILABLE.withDescription("server shutting down").asRuntimeException();
      } finally {
        lock.unlock();
      }
    }

    private boolean fits(long bytes) {
      boolean keepsUp = ready.getAsBoolean();
      if (used + bytes <= (keepsUp ? limit : limit - limit / 4)) {
        return true;
      }
      // An event larger than the budget still has to go out some time.
      return keepsUp && used == unread;
    }

    /** The transport has room again: all but the last bytes were taken. */
    void readyAgain() {
      lock.lock();
      try {
        settle();
      } finally {
        lock.unlock();
      }
    }

    private void settle() {
      if (unread > READY_BYTES && ready.getAsBoolean()) {
        giveBack(unread - READY_BYTES);
      }
    }

    private void giveBack(long bytes) {
      unread -= bytes;
      taken += bytes;
      used -= bytes;
      changed.signalAll();
    }

    /** The client has everything, or is gone. */
    void end() {
      lock.lock();
      try {
        over = true;
        giveBack(unread);
      } finally {
        lock.unlock();
      }
    }
  }
}
