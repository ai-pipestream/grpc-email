package ai.pipestream.email.parse;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Bytes of unknown length, collected in blocks. A growing array has to be
 * copied into one twice its size each time it fills, so near the end it holds
 * a large upload two or three times over; here a full block stays where it is
 * and the next one is added, so what is held is what arrived, plus the unused
 * end of one block.
 *
 * <p>Bytes that must be scanned while they arrive are first kept in one array,
 * which does grow by doubling, until {@link #endScannable} says the scan is
 * over.
 *
 * <p>Not safe for use by several threads at once.
 */
public final class ByteBlocks extends OutputStream {

  private static final int MIN_BLOCK = 8 * 1024;
  /** Just under 256 KiB: with its header, one of that size leaves a fourth of a G1 region unused. */
  private static final int MAX_BLOCK = 256 * 1024 - 64;
  private static final byte[] NOTHING = new byte[0];
  /** The longest array every JVM will allocate. */
  private static final int MAX_ARRAY = Integer.MAX_VALUE - 8;

  /** Blocks filled to their last byte. */
  private final List<byte[]> full = new ArrayList<>();
  private byte[] block;
  private int used;
  private int length;
  private boolean scannable;

  /** Holds nothing until something is written: a call may wait long before that. */
  private ByteBlocks(boolean scannable) {
    this.block = NOTHING;
    this.scannable = scannable;
  }

  /** For bytes nobody looks at until they are all there. */
  static ByteBlocks unscanned() {
    return new ByteBlocks(false);
  }

  /** For bytes that are scanned through {@link #scanned} as they arrive. */
  public static ByteBlocks scannable() {
    return new ByteBlocks(true);
  }

  /** How many bytes were written. */
  public int length() {
    return length;
  }

  /**
   * The array that holds every byte written so far, from index 0; only its
   * first {@link #length} bytes mean anything, and the next write may replace it.
   */
  public byte[] scanned() {
    if (!scannable) {
      throw new IllegalStateException("the bytes are no longer kept in one array");
    }
    return block;
  }

  /** Ends the scan: from here on, nothing written is moved to make room for more. */
  public void endScannable() {
    scannable = false;
  }

  @Override
  public void write(int value) {
    write(new byte[] {(byte) value}, 0, 1);
  }

  @Override
  public void write(byte[] source, int offset, int count) {
    Objects.checkFromIndexSize(offset, count, source.length);
    int total = Math.addExact(length, count);
    if (scannable && count > block.length - used) {
      long doubled = Math.clamp(2L * block.length, MIN_BLOCK, MAX_ARRAY);
      block = Arrays.copyOf(block, (int) Math.max(total, doubled));
    }
    int from = offset;
    int left = count;
    while (left > 0) {
      if (used == block.length) {
        addBlock();
      }
      int taken = Math.min(left, block.length - used);
      System.arraycopy(source, from, block, used, taken);
      used += taken;
      length += taken;
      from += taken;
      left -= taken;
    }
  }

  /** Blocks grow with what is already there, so a small payload costs a small block. */
  private void addBlock() {
    if (used > 0) {
      full.add(block);
    }
    block = new byte[Math.clamp(length, MIN_BLOCK, MAX_BLOCK)];
    used = 0;
  }

  /**
   * Hands every byte over in one array and forgets them. While the array is
   * filled the bytes exist twice, unless one block holds exactly all of them:
   * then that block is the array.
   */
  public byte[] take() {
    byte[] all;
    if (full.isEmpty() && used == block.length) {
      all = block;
    } else {
      all = new byte[length];
      int at = 0;
      for (byte[] earlier : full) {
        System.arraycopy(earlier, 0, all, at, earlier.length);
        at += earlier.length;
      }
      System.arraycopy(block, 0, all, at, used);
    }
    full.clear();
    block = NOTHING;
    used = 0;
    length = 0;
    return all;
  }

  /**
   * Hands every byte over and forgets them. Full blocks are shared; the last
   * one is copied unless it is full too, or its unused end would live as long
   * as the bytes, which for a small payload is most of the block.
   */
  ByteString takeByteString() {
    List<ByteString> parts = new ArrayList<>(full.size() + 1);
    for (byte[] earlier : full) {
      parts.add(UnsafeByteOperations.unsafeWrap(earlier));
    }
    parts.add(used == block.length
        ? UnsafeByteOperations.unsafeWrap(block)
        : ByteString.copyFrom(block, 0, used));
    full.clear();
    block = NOTHING;
    used = 0;
    length = 0;
    return ByteString.copyFrom(parts);
  }
}
