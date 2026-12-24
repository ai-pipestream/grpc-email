package ai.pipestream.email.parse;

import com.google.protobuf.ByteString;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Objects;

/**
 * Where an attachment's bytes go as they are decoded. It counts them and keeps
 * the first few, which is all a listing needs; the rest are kept only when the
 * caller will use them and they stay within its limit. The first byte past the
 * limit drops what was kept, and the counting goes on. A TNEF container is
 * needed whole whoever asks, so one is kept from the moment its signature is
 * there, whatever the limit.
 */
final class PayloadProbe extends OutputStream {

  /** More than it takes to recognise a container. */
  static final int HEAD_LENGTH = 16;

  /** The limit of a caller that wants no bytes. */
  static final long KEEP_NOTHING = -1;

  private final byte[] head = new byte[HEAD_LENGTH];
  private final long keepUpTo;
  private long size;
  private boolean container;
  /** Null when no bytes are wanted, or there were too many. */
  private ByteBlocks kept;

  private PayloadProbe(long keepUpTo, ByteBlocks kept) {
    this.keepUpTo = keepUpTo;
    this.kept = kept;
  }

  /** Keeps a payload of at most {@code limit} bytes, or none with {@link #KEEP_NOTHING}. */
  static PayloadProbe keepingUpTo(long limit) {
    return new PayloadProbe(limit, limit < 0 ? null : ByteBlocks.unscanned());
  }

  @Override
  public void write(int value) {
    write(new byte[] {(byte) value}, 0, 1);
  }

  @Override
  public void write(byte[] source, int offset, int count) {
    Objects.checkFromIndexSize(offset, count, source.length);
    if (size < HEAD_LENGTH) {
      int at = (int) size;
      System.arraycopy(source, offset, head, at, Math.min(count, HEAD_LENGTH - at));
    }
    long before = size;
    size += count;
    if (before < TnefContainer.HEADER_LENGTH && TnefContainer.isTnef(head())) {
      container = true;
      if (kept == null) {
        kept = ByteBlocks.unscanned();
        kept.write(head, 0, (int) before);
      }
    }
    if (kept == null) {
      return;
    }
    if (size > keepUpTo && !container) {
      kept = null;
    } else {
      kept.write(source, offset, count);
    }
  }

  /** How many bytes the payload has, kept or not. */
  long size() {
    return size;
  }

  /** The payload's first {@link #HEAD_LENGTH} bytes, or all of a shorter one. */
  byte[] head() {
    return Arrays.copyOf(head, (int) Math.min(size, HEAD_LENGTH));
  }

  /** Whether the payload is a TNEF container, by its signature; one is always kept. */
  boolean isContainer() {
    return container;
  }

  /** Whether the whole payload is here to be taken. */
  boolean isKept() {
    return kept != null;
  }

  /** The whole payload in one array, handed over once; only when it was kept. */
  byte[] takeArray() {
    return takeKept().take();
  }

  /** The whole payload, uncopied, handed over once; only when it was kept. */
  ByteString takeBytes() {
    return takeKept().takeByteString();
  }

  private ByteBlocks takeKept() {
    if (kept == null) {
      throw new IllegalStateException("the payload's " + size + " bytes were not kept");
    }
    ByteBlocks bytes = kept;
    kept = null;
    return bytes;
  }
}
