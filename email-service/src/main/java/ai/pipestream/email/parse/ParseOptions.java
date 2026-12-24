package ai.pipestream.email.parse;

import ai.pipestream.email.v1.Attachment;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;

/**
 * Per-parse knobs, already reconciled against the server's own limits. The
 * wire options are advisory requests; this is what the parser actually does.
 *
 * <p>{@code listAttachments} is the resolved answer, not the raw wire bool:
 * the server folds {@code omit_attachment_list}, {@code list_attachments} and
 * {@code include_attachment_bytes} into one decision before building this
 * record, so nothing downstream has to know the polarity of any of them.
 *
 * @param documentId caller identifier echoed back in EmailInfo
 * @param filename advisory source filename from the caller, recorded as
 *     DocumentOrigin.filename and never used for format detection
 * @param contentType advisory content type from the caller, recorded but
 *     never trusted; the container format comes from the bytes
 * @param listAttachments emit an Attachment event per attachment
 * @param includeAttachmentBytes populate Attachment.data (implies listing)
 * @param maxAttachmentBytes per-attachment payload cap; larger payloads are
 *     described without their bytes rather than failing the parse
 */
public record ParseOptions(
    String documentId,
    String filename,
    String contentType,
    boolean listAttachments,
    boolean includeAttachmentBytes,
    long maxAttachmentBytes) {

  /** Whether an Attachment event should reach the wire at all. */
  public boolean emitAttachments() {
    return listAttachments || includeAttachmentBytes;
  }

  /** How large an attachment's payload may be and still be kept for the client. */
  long payloadLimit() {
    return includeAttachmentBytes ? maxAttachmentBytes : PayloadProbe.KEEP_NOTHING;
  }

  /**
   * Puts the payload on an attachment when the client asked for bytes and
   * they fit the per-attachment cap; a payload over the cap is described
   * without its bytes, and the sink is told why.
   */
  void attachPayload(Attachment.Builder attachment, PayloadProbe payload, ParseSink sink) {
    if (carriesPayload(attachment, payload.size(), sink)) {
      attachment.setData(payload.takeBytes());
    }
  }

  /** The same, for a payload that is already an array, which nothing may write to again. */
  void attachPayload(Attachment.Builder attachment, byte[] payload, ParseSink sink) {
    attachPayload(attachment, payload, 0, payload.length, sink);
  }

  /**
   * The same, for a payload that is a slice of such an array. The whole array
   * is shared; a part of it is copied, or it would keep all of the array alive.
   */
  void attachPayload(
      Attachment.Builder attachment, byte[] source, int offset, int length, ParseSink sink) {
    if (carriesPayload(attachment, length, sink)) {
      attachment.setData(length == source.length
          ? UnsafeByteOperations.unsafeWrap(source)
          : ByteString.copyFrom(source, offset, length));
    }
  }

  private boolean carriesPayload(Attachment.Builder attachment, long size, ParseSink sink) {
    if (!includeAttachmentBytes) {
      return false;
    }
    if (size > maxAttachmentBytes) {
      sink.warn("attachment " + attachment.getIndex() + " (" + size
          + " bytes) exceeds the per-attachment cap; described without its bytes");
      return false;
    }
    return true;
  }
}
