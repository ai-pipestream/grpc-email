# grpc-email

gRPC collector for RFC 822 .eml and Outlook .msg, projecting into the gRParse Document data plane.

A standalone gRPC server that turns email bytes into typed events: envelope,
body parts, attachments, status. One JVM: Jakarta Mail for `.eml`, Apache POI
HSMF for `.msg`. There is no Python in the serving path.

Two properties define the service:

1. **The live stream is the product.** The server emits the envelope the
   moment the header block has arrived. On a chunked `.eml` upload that is
   *before the client has finished sending*. Then every body part and
   attachment as the MIME walk reaches it. `ParseStatus` is a trailer of
   counts and warnings, never the payload.
2. **Nothing touches disk.** Message bytes live in memory for the duration of
   the RPC. No temp files, no subprocesses; the container runs `--read-only`.

```mermaid
flowchart LR
    client[Client] -->|"options, then EmailChunk stream"| svc[EmailParseService]
    svc --> sniff[EmailSniffer<br/>format from bytes]
    sniff -->|EML| eml[EmlParser<br/>Jakarta Mail]
    sniff -->|MSG| msg[MsgParser<br/>POI HSMF MAPIMessage]
    eml --> events[typed events]
    msg --> events
    events --> fold{emit_document?}
    fold -->|yes| doc[EmailDocumentFold<br/>Document event]
    fold -->|no| out
    doc --> out[ParseEmailResponse stream:<br/>EmailInfo, BodyPart, Attachment,<br/>Document, ParseStatus]
    out --> client
```

## Start here (humans and LLMs)

1. [`AGENTS.md`](AGENTS.md): read order, definition of done, git
2. [`docs/architecture.md`](docs/architecture.md): where this sits, language, live stream
3. [`docs/design.md`](docs/design.md): wire API, Document mapping, tests
4. [`docs/guidelines.md`](docs/guidelines.md): fleet rules (streaming, proto, diskless, git)

## Wire API

`ai.pipestream.email.v1.EmailParseService`, defined in
[`proto/ai/pipestream/email/v1/email_service.proto`](proto/ai/pipestream/email/v1/email_service.proto):

```text
rpc ParseEmail(stream ParseEmailRequest) returns (stream ParseEmailResponse);
rpc GetServiceInfo(GetServiceInfoRequest) returns (GetServiceInfoResponse);
```

**Request.** Exactly one `ParseEmailOptions` first, then `EmailChunk`
messages in file order with `complete=true` on the last, then half-close.
Options: `document_id`, advisory `filename` / `content_type` (recorded, never
trusted), `omit_attachment_list` (attachments are listed by default; this
suppresses the events), `list_attachments` (the historical opt-in, kept for
older clients), `include_attachment_bytes`, `max_document_mib` (a client may
lower the server's ceiling, never raise it), `emit_document` (opt into the
Document projection below).

**Response.** A `ParseEmailResponse` per event, `oneof event`:

| Event | When | Carries |
|---|---|---|
| `EmailInfo` | first, from headers alone | format, subject, role-tagged addresses (name, addr-spec, and for `.msg` the stored non-SMTP address and its type), dates, message-id, in-reply-to (scalar plus every id), references, MAPI conversation topic and index for `.msg`, root content type, the full header list, and `unparsed_headers`: the names of headers that were present but could not be read (a `Date` that will not parse, a `Received` date clause that will not parse, an address list part kept verbatim), each with a `STATE_PARTIAL` warning |
| `BodyPart` | per text part, in MIME order | `part_id`, `PLAIN`/`HTML` + `content_type_raw`, UTF-8 text, declared charset, the charset actually used and whether it was a fallback, MAPI source property for `.msg` |
| `Attachment` | per attachment, unless `omit_attachment_list` | index, filename, content type, size, content id, inline flag, optional bytes |
| `Document` | once, immediately before the trailer, only when `emit_document` | the whole message as one `ai.pipestream.document.v1.Document` |
| `ParseStatus` | last, exactly once | `STATE_OK` / `STATE_PARTIAL`, warnings (the first 100, then a count of the rest), counts, message size, `encrypted` |

Format is detected from the bytes (OLE2 signature, or an RFC 822 header block
that carries at least one real mail field). The advisory content type is never
consulted. HTML bodies are emitted verbatim for the HTML collector; they are
not parsed here. Attachment payloads stay off the wire unless asked for.

`GetServiceInfo` reports versions, supported formats, and the limits above,
for orchestrators and tool facades. Its `ui` field is the shared `UiInfo`
advertisement the demo shell reads to build its tab bar.

**Errors** are gRPC status codes, never a partial success dressed up as one:

| Code | Cause |
|---|---|
| `INVALID_ARGUMENT` | no bytes, no `complete` chunk, a chunk before options, repeated options, headers that never ended, a corrupt or truncated container, structure nested too deeply for a parsing library to follow |
| `UNIMPLEMENTED` | bytes are not email (including an OLE2 file that is not MAPI) |
| `RESOURCE_EXHAUSTED` | over the effective byte cap, a parse that ran out of memory, or no room for its events because clients do not read theirs (`GRPC_EMAIL_MAX_UNREAD_MIB`) |
| `DEADLINE_EXCEEDED` | the upload made no progress for the idle timeout while the server waited for it (empty chunks do not count) |
| `INTERNAL` | unexpected parser fault |

Every call ends with a status: an `Error` thrown mid-parse (a
`StackOverflowError`, an `OutOfMemoryError`) is mapped like any other
failure instead of escaping the parse thread and leaving the client to wait
for its deadline.

`grpc.health.v1.Health` and server reflection (v1 and v1alpha) are registered.

### Event ordering

Events follow MIME document order, which for every shape real mail uses
(`text/plain`, `multipart/alternative`, `multipart/mixed` with trailing
attachments) is envelope, plain, HTML, attachments, status. A message
that puts an attachment part *before* its text part gets those two events in
that order; the collector streams what it reads rather than holding parts
back to impose a grouping. `part_id` is the dotted MIME path, so clients that
care can re-sort.

## Document projection

`emit_document` turns on a second, lossy view of the same parse: the server
folds its own outgoing events into one `ai.pipestream.document.v1.Document`
and sends it as the `document` event, immediately before the trailer. The
typed events stay exactly as they were, so a client can diff the two streams,
and with the option off the fold never runs.

The fold lives in [`EmailDocumentFold`](email-service/src/main/java/ai/pipestream/email/document/EmailDocumentFold.java),
is fed the very messages the server writes, and is single-pass. What it maps
is [`docs/design.md` §4](docs/design.md). The short version: the subject
becomes `Document.name` and a `TitleItem`, the first body child. The envelope
becomes `Document.email`, the schema's own typed slot: every mailbox an
`EmailParty` with its display name and its addr-spec apart, every threading id
its own repeated element, the conversation index the packed bytes it is, and
the sent instant a `Timestamp` beside `sent_raw`, the Date header's own
spelling. `Reply-To` and `Sender` are parties too (`reply_to`, `sender`), the
delivery time is `received` beside `received_raw`, the root part's declared
type is `content_type`, and an Exchange or X.400 address rides on its party as
`native_address` with its `address_type`. The fold writes nothing into
`custom_fields` or `extra`: every fact has a typed field. Each `text/plain` part
becomes one `TextItem` per blank-line-separated paragraph, and every item that
came from a part names it in a second `source` entry, a typed `MimePartSource`
(`part_id`, `content_id`, `content_type`). Listed attachments become a `GROUP_LABEL_LIST` group named
`attachments`, one line per attachment. An inline image (`inline`, `image/*`,
with a content id) becomes a `PictureItem` whose `ImageRef.uri` is
**`part:<part_id>`**, a pointer into the typed stream you are already reading
(`part:1.3` for a MIME path, `part:attach:1` for a MAPI storage,
`part:1.2/attach:0` for an attachment unpacked from a winmail.dat). Bytes are
never embedded: a Document is one gRPC message, and attachment payloads
belong on `Attachment.data`.

Not parsed, deliberately: HTML bodies (the HTML collector parses those, and
its items merge into this fragment downstream). The Document still names
each one: a `SubDocumentRef` in `Document.attachments` with `kind` `body`,
id `part:<part_id>` (the `BodyPart` event with that part id), media type
`text/html` and the size of its text, so a client of the Document alone can
tell that an HTML-only message has a body it must send to another parser.
Not mapped at all: the lossless header list, and provenance. Email has no pages, so `prov` stays empty rather than carrying
an invented page number.

## Formats

- **`.eml`**: Jakarta Mail over the in-memory bytes, with the leniency real
  mailboxes need applied per part rather than through Jakarta Mail's
  JVM-wide System properties (which it reads instead of the `Session`). One
  damaged part never fails the message: a base64 or uuencoded part cut short
  keeps every byte that decoded, a part with an unknown
  `Content-Transfer-Encoding` keeps its bytes undecoded, each with a
  `STATE_PARTIAL` warning naming what was repaired. Body text is decoded
  strictly from the part's own bytes, not by Jakarta Mail's replacing
  reader: when the bytes are not valid in the declared charset, the charset
  is unknown, or none is declared and the bytes are not US-ASCII, the body is
  read as UTF-8 when it is valid UTF-8, kept in its charset with each damaged
  sequence replaced by U+FFFD when it is mostly valid there, and otherwise
  read as windows-1252 or ISO-8859-1. `BodyPart.charset_detected`,
  `charset_fallback` and `undecodable_sequences` say which, with a
  `STATE_PARTIAL` warning naming the part. An attachment name that RFC 2231
  encodes without naming a charset (`filename*=''...`) is read by the same rule
  and warns the same way. Encoded words decode even
  when a mailer glued them to the surrounding text, an unquoted filename with
  spaces survives the strict parameter grammar, and a multipart that carries
  no parts keeps its text as a plain body. Multipart nesting is walked at most
  32 levels deep and over at most eight times the message's size in
  multipart bytes (Jakarta Mail rescans each level to find its boundaries);
  a subtree past either bound is emitted whole, as one opaque attachment,
  with a warning. A message that yields no `text/plain` or `text/html` body
  says so in a warning. When its root is an encryption envelope (S/MIME
  `application/pkcs7-mime` other than signed, compressed or certs-only, or
  `multipart/encrypted`), `ParseStatus.encrypted` is set, the warning says
  the content was not read, and the sealed payload is listed as an
  attachment; nothing here decrypts.
- **TNEF (`winmail.dat`, `application/ms-tnef`)**, in either format: an
  attachment whose bytes carry the TNEF signature is unpacked, whatever it
  was labelled. The attachments inside it take its place, named under the
  container's part path (`1.2/attach:0`, or `attach:3/attach:0` inside a
  `.msg`); its body is used only when the message has none of its own
  (plain or HTML as stored, RTF reduced to plain text with a warning, part
  ids like `1.2/body:rtf`). The records are framed here and only the MAPI
  property lists go to POI's HMEF, so one damaged record costs only itself
  and a container cut short keeps everything before the cut. POI's 1 MB
  per-property ceiling is raised to the upload cap, so bodies over 1 MB
  survive while a property claiming more than the cap is refused. Bytes that
  carry the signature but no readable record stay one opaque attachment,
  with a warning. Nothing inside a container is unpacked in turn.
- **`.msg`**: POI `MAPIMessage`. Recipients are role-tagged from
  `PidTagRecipientType` (1 to / 2 cc / 3 bcc). A party inside the sender's
  Exchange organisation is stored under an X.500 directory name, not a
  mailbox, so the SMTP address is looked for wherever the message can hold
  it: `PidTagSenderSmtpAddress`, the represented party's SMTP address when
  it is the same directory entry, and the transport `Sender` / `From`
  header for the sender; `PidTagSmtpAddress`, a display name that is a bare
  address, and an `SMTP:` search key for a recipient. The directory name
  goes out in `Address.native_address` with `Address.address_type` (`EX`),
  never in `address`; when no SMTP address exists anywhere, `address` is
  empty and the parse is `STATE_PARTIAL` with a warning (one for the
  sender, one counting the recipients). A recipient entry with neither a
  name nor an address is left out and counted. Bodies come from `PidTagBody`
  and `PidTagHtml`; HTML wins over RTF, and an RTF-only message gets
  best-effort plain text with a `STATE_PARTIAL` warning, since v1 ships no
  RTF layout engine. A body that is present and cannot be read (a
  compressed RTF stream that does not decompress, say) is warned about
  under its property name with the cause; only a message with no body
  property at all is reported as carrying no body. The RTF's `\'hh` bytes are decoded in their code
  page (the document's `\ansicpg`, 1252 by default, or the one the font in
  force names with `\fcharset` or `\cpg`), double-byte code pages
  included; `BodyPart.charset_detected` names it, and a code page this
  service cannot decode keeps its bytes as ISO-8859-1 with
  `charset_fallback` set and a warning. An HTML body stored as bytes is
  decoded strictly in the code page `PidTagInternetCodepage` names, by the
  same rule as an `.eml` body: when the bytes do not fit it, or no code page
  is stored and they are not US-ASCII, the body is read as UTF-8 when valid
  and otherwise windows-1252, flagged on the `BodyPart` and warned about
  (the same holds for an HTML body or an `attBody` inside a TNEF
  container). Transport headers are surfaced when the message kept
  them; MAPI properties are never dressed up as headers they are not.
  Outlook stores an embedded message as a nested storage directory rather
  than a byte stream, so that directory is repacked into a standalone `.msg`
  and emitted as the attachment's payload: the nested message is deferred to
  the coordinator, not destroyed. An attachment with neither a data stream
  nor an embedded storage (a file attached by reference) is listed with
  size 0 and a warning. `PidTagConversationIndex` rides as
  `EmailInfo.conversation_index_raw`, the bytes the store kept.

Out of scope for v1: sending mail, IMAP/POP, PST/OST, S/MIME decryption, DKIM
verification, expanding embedded `message/rfc822` and Outlook attachments in
place (their bytes are handed over so the coordinator can re-parse them).

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `GRPC_EMAIL_PORT` | `50054` | Listen port |
| `GRPC_EMAIL_MAX_DOCUMENT_MIB` | `64` | Per-message byte cap (`RESOURCE_EXHAUSTED` above it) |
| `GRPC_EMAIL_MAX_ATTACHMENT_MIB` | `32` | Per-attachment payload cap for `include_attachment_bytes`; larger attachments are still described, just without their bytes |
| `GRPC_EMAIL_MAX_CONCURRENT_PARSES` | `max(2, CPU cores)` | Calls admitted at once, upload and parse together; further calls wait, unread |
| `GRPC_EMAIL_MAX_UNREAD_MIB` | 3/4 of the JVM's maximum heap | Events that clients have not read yet, over all calls; they lie outside the heap, where the JVM allows as much memory again. When it is used up, parses wait, and calls that get no room end with `RESOURCE_EXHAUSTED` |
| `GRPC_EMAIL_IDLE_TIMEOUT_SECONDS` | `30` | Longest wait for the upload to make progress (options, a chunk with bytes, the complete chunk); an empty chunk does not reset it. Past it the call ends with `DEADLINE_EXCEEDED` and frees its parse slot. A call waiting for a slot is not timed: nobody is reading it yet. Also the longest a call waits in all for clients to read, with a second more for each MiB it was sent; past that it ends with `RESOURCE_EXHAUSTED` |
| `GRPC_EMAIL_UPLOAD_TIMEOUT_SECONDS` | `300` | Longest a call's whole upload may take, counted from the moment it holds its parse slot; past it the call ends with `DEADLINE_EXCEEDED` and frees its slot, however steadily it was sending |
| `GRPC_EMAIL_METRICS_INTERVAL_SECONDS` | `60` | Metrics line interval, `0` disables |

Metrics are a stdout line on the interval:

```text
grpc-email metrics: messages{parsed=12,rejected=1,failed=0} content{body_parts=19,attachments=7,bytes=418233}
```

A client that sets `include_attachment_bytes` must raise its own
`maxInboundMessageSize`; gRPC's 4 MiB default will reject a large attachment
event.

## Build and run

```bash
./gradlew build                  # compiles and runs the full test suite
./gradlew :email-service:run     # listens on :50054

buf lint                         # proto: STANDARD + COMMENTS, no comment ignores
buf breaking --against '.git#branch=main'

docker build -t grpc-email .
docker run --rm --read-only -p 50054:50054 grpc-email
```

The image build runs the test suite, so an image never ships from a tree
whose tests did not pass. `--read-only` works because the server never
writes.

## Web demo

[`demos/node-client`](demos/node-client) is a dependency-light Node bridge
(`@grpc/grpc-js` + `@grpc/proto-loader` only) plus a browser page that makes
the live stream visible: the browser POSTs an `.eml` and reads Server-Sent
Events off the same response, so the envelope appears while the upload bar is
still filling. [`demos/sample-data`](demos/sample-data) ships two tiny
hand-authored `.eml` fixtures.

```bash
cd demos/node-client
npm install
npm start                  # http://127.0.0.1:8090, bridge to 127.0.0.1:50054
```

`GRPC_EMAIL_ADDR` points the bridge elsewhere, `PORT` moves the page, and
`UI_BASE=/ui/email` serves it under the prefix the demo shell proxies to.

## Concurrency model

One parse per request on a virtual thread, with a semaphore bounding how many
calls are in flight. The bound protects heap, not CPU: the upload buffer, the
MIME tree and the MAPI property maps are all held whole in memory, so a call
takes its slot when its options arrive, before a single chunk is read, and
keeps it until its trailer or its error. A call queued behind a busy server
is simply not read: gRPC flow control leaves its bytes in the client's send
window, so waiting callers hold no buffers. A poisoned message fails its own
RPC and nothing else.

What one `.eml` call needs, to size the bound for a container's heap:

- **While uploading and parsing**: the message, once.
- **When the upload ends**: the message twice, for the moment in which it is
  put together in one array. A message whose header block never ends is the
  exception: it is searched as it arrives, in an array that grows by
  doubling, and can take about four times its size, and much more when its
  lines are very short.
- **For an attachment**: nothing in proportion to its size when only listed.
  Its bytes are counted as they are decoded and not kept. With
  `include_attachment_bytes`, the decoded bytes of each attachment under
  `GRPC_EMAIL_MAX_ATTACHMENT_MIB`, until its event is sent.
- **For a `winmail.dat`**: its decoded bytes, because it is read as a whole.
- **For a body part**: its bytes, its text and its event, together about five
  times its size for plain ASCII text, and up to eight or more otherwise.

A `.msg` is held twice or more: POI reads every property, attachments
included, into memory of its own.

What a client has not read yet waits in memory outside the heap, and all calls
together may leave `GRPC_EMAIL_MAX_UNREAD_MIB` there. While there is room, a
call finishes and gives its slot back however slowly its client reads. When
the room is used up, a parse waits with its slot, and its message stays in
memory for as long as it waits. The last quarter is for calls whose client
keeps up (less than 1 MiB is waiting for it), so clients that do not read
cannot stop one that does. What an ended call has left unread counts until the
client has taken all of it or is gone.

A call waits for the idle timeout in all, and one second for each MiB it was
sent. Then it ends with `RESOURCE_EXHAUSTED` and frees its slot. A client that
opens many large calls should therefore read them at the same time, or open
the next one when it has read the last. A connection that never reads keeps
its share of the room until it is closed; it can hold up large mails for
others, but not use up the server's memory.

A client that cancels, or whose deadline passes, stops its parse at the next
part and gives the slot back at once; nothing more is written to it. A
client that simply stops sending mid-upload, deadline or not, is ended with
`DEADLINE_EXCEEDED` once the idle timeout passes with no progress
(`GRPC_EMAIL_IDLE_TIMEOUT_SECONDS`, 30 s, as in the fleet's other
collectors), and its slot comes back. Empty chunks are not progress, so a
client cannot keep its slot by trickling them. Nor can it by trickling
bytes: once admitted, the whole upload must finish within the upload timeout
(`GRPC_EMAIL_UPLOAD_TIMEOUT_SECONDS`, 300 s), or the call ends with
`DEADLINE_EXCEEDED` and its slot comes back.

## Tests

`./gradlew test` runs 345 tests with no network and no committed binaries.
`./gradlew build` and `./gradlew check` run them a second time with ISO-8859-1
as the JVM's default charset (`testLatin1Default`), because what a message says
must not depend on how the server's JVM is set up.
Fixtures are authored in memory: Jakarta Mail writes the `.eml`, and
`MsgFixtures` builds `.msg` bytes from the MS-OXMSG layout up (compound-file
streams, property chunks, recipient and attachment storages, an uncompressed
`PidTagRtfCompressed` stream), because POI can read `.msg` but not write one.
`TnefFixtures` does the same for `winmail.dat`, from the MS-OXTNEF layout.

Damaged and hostile input is written by hand: a base64 body or attachment
cut short, an unknown transfer encoding, an unquoted filename, a multipart
with no parts, nesting past the depth cap and past the scan budget, an
overlong RTF parameter, and TNEF containers that are whole, cut short,
unreadable, flooded with empty slots, carrying HTML and RTF bodies over
1 MB, or holding a property whose length claims more than the upload cap. `ServiceRobustnessTest` throws
`Error`s onto the parse thread and cancels, expires, stalls and queues calls
against a one-slot server, so a call that never ends or a slot that never
comes back stalls the suite.

The liveness assertions are load-bearing: one test half-uploads a message and
requires the envelope to arrive before the rest is sent, another requires
every body part and attachment to be its own message ahead of the trailer.
Rework the server into a batch and they fail.

The Document fold is tested twice over: as a unit, on synthesized event
streams, with a structural integrity check (unique self refs, symmetric
parent/child links, no dangling refs) asserted on every document it builds;
and on the wire, where the document must arrive exactly once, immediately
before the trailer, saying the same things the typed events said.

## Remotes

- **Forgejo** (`git.rokkon.com/ai-pipestream/grpc-email`) is the source of truth. `main` lives here.
- **GitHub** is a public push-mirror of `main`. Do not merge to GitHub `main`.
- GitHub's default branch is `development` so LLM / `gh` work lands there instead of clobbering the mirror.

Push Forgejo first. GitHub `main` updates from the Forgejo push-mirror.
