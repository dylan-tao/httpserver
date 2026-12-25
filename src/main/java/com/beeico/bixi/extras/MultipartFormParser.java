package com.beeico.bixi.extras;

import com.beeico.bixi.api.ServerConfig;
import com.beeico.bixi.internal.UnsyncedBufferedInputStream;
import com.beeico.bixi.internal.UnsyncedBufferedOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

/**
 * parse multipart form data
 */
public final class MultipartFormParser {

  /** CONTENT_TYPE_PREFIX. */
  private static final String CONTENT_TYPE_PREFIX = "content-type:";

  /** MULTIPART_PREFIX. */
  private static final String MULTIPART_PREFIX = "multipart/";

  /** getLogger. */
  static final System.Logger logger = System.getLogger("com.beeico.bixi.MultipartFormParser");

  /**
   * parser-created files pending best-effort exit cleanup. bounded: the
   * registry must not grow without limit (the File.deleteOnExit() leak this
   * replaces grew ~100-200B per upload forever); beyond the cap NEW files
   * are not tracked and simply survive on disk. only files the PARSER
   * created are tracked - a shared storage directory's other contents are
   * never touched
   */
  private static final java.util.concurrent.ConcurrentLinkedQueue<Path> CREATED_FILES =
      new java.util.concurrent.ConcurrentLinkedQueue<>();

  /** trackedFileCount. */
  private static final java.util.concurrent.atomic.AtomicInteger trackedFileCount =
      new java.util.concurrent.atomic.AtomicInteger();

  /** CLEANUP_HOOK_REGISTERED. */
  private static final java.util.concurrent.atomic.AtomicBoolean CLEANUP_HOOK_REGISTERED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** RFC 2046 5.1.1: 1*69 bcharsnospace / bchars, so at most 70 characters */
  private static final int MAX_BOUNDARY_LENGTH = 70;

  private MultipartFormParser() {}

  /**
   * a multipart part.
   * either data or file will be non-null, but not both.
   * @param contentType if non-null, the content type of the data
   * @param filename if non-null, the form provided filename
   * @param file if non-null, points to the uploaded file data (the name may
   *          differ from filename). The storage directory's contents are deleted
   *          best-effort at JVM exit.
   * @param data if non-null, contains the part data as a String.
   */
  public record Part(String contentType, String filename, String data, File file) {

  }

  private static void trackForExitCleanup(final File file, final int maxTrackedFiles) {
    if (CLEANUP_HOOK_REGISTERED.compareAndSet(false, true)) {
      Runtime.getRuntime().addShutdownHook(new Thread(() -> {
        Path p;
        while ((p = CREATED_FILES.poll()) != null) {
          try {
            java.nio.file.Files.deleteIfExists(p);
          } catch (IOException ignored) {
            // best effort: a locked file simply survives
          }
        }
      }, "beeico-bixi-multipart-cleanup"));
    }
    if (trackedFileCount.incrementAndGet() <= maxTrackedFiles) {
      CREATED_FILES.offer(file.toPath());
    } else {
      trackedFileCount.decrementAndGet();
    }
  }

  /**
   * release a path the abort cleanup already deleted:
   * frees the tracking slot so cumulative aborts cannot exhaust the
   * shutdown-hook backstop. removes BEFORE decrementing: a path that was
   * never offered (over the cap at track time) never held a slot
   */
  private static void untrackForExitCleanup(final Path p) {
    if (CREATED_FILES.remove(p)) {
      trackedFileCount.decrementAndGet();
    }
  }

  private record PartMetadata(String contentType, String name, String filename) {

  }

  /**
   * parse a multipart input stream, write files to storage. The caller is
   * responsible to delete files when they are no longer needed.
   * <p>
   * the part size cap is the JVM-wide default rather than the cap of the server that received the
   * upload: a caller holding an exchange should hand its config over instead
   * @return a map of key to either a String (non-file) or a File
   * @see #parse(String, String, InputStream, Path, ServerConfig)
   * @param encoding the charset name from the request, or {@code null} for ISO-8859-1
   * @param contentType the {@code Content-Type} header including the boundary
   * @param is the request body stream
   * @param storage directory where uploaded files are written
   * @throws java.io.IOException if reading fails, the boundary is missing or a limit is exceeded
   */
  public static Map<String, List<Part>> parse(final String encoding, final String contentType, final InputStream is,
      final Path storage) throws IOException {
    return parse(encoding, contentType, is, storage, ServerConfig.defaults());
  }

  /**
   * parse with the effective per-server configuration
   * @param encoding the charset name from the request, or {@code null} for ISO-8859-1
   * @param contentType the {@code Content-Type} header including the boundary
   * @param is the request body stream
   * @param storage directory where uploaded files are written
   * @param config server configuration supplying the form limits
   * @return a map from field name to its parts
   * @throws java.io.IOException if reading fails, the boundary is missing or a limit is exceeded
   */
  public static Map<String, List<Part>> parse(final String encoding, final String contentType, InputStream is,
      final Path storage, final ServerConfig config) throws IOException {
    // the charset name arrives on the client's Content-Type: an unsupported
    // one is client input, so it leaves on the IOException (4xx) channel
    // rather than as an UnsupportedCharsetException 500
    final Charset charset;
    if (encoding == null) {
      charset = StandardCharsets.ISO_8859_1;
    } else {
      try {
        charset = Charset.forName(encoding);
      } catch (IllegalArgumentException bad) {
        throw new IOException("unsupported multipart charset: " + encoding, bad);
      }
    }

    final String boundary = parseBoundary(contentType);

    // an unsynchronized buffered stream: the parser reads single bytes, and
    // BufferedInputStream.read() is synchronized per byte
    // the configured connection buffer size: this wrap exists to amortize
    // the LeftOver lock across single-byte reads, so it follows the same
    // sizing knob as the connection buffers
    is = new UnsyncedBufferedInputStream(is, config.getConnectionBufferSize());
    // every byte of the body - the preamble scan, part headers, and part
    // data - counts against the total cap: a cap over part DATA alone lets a
    // boundary-less or header-heavy body stream unbounded bytes without ever
    // tripping it
    is = new BoundedInputStream(is, config.getFormMaxSize());

    final Map<String, List<Part>> results = new HashMap<>();
    // files this parse already created: an aborted parse never returns
    // results, so its files are nobody's responsibility - they are deleted
    // on the way out (the exit-hook tracking stays as a backstop for
    // files created before the cleanup existed, and for crashes)
    final java.util.List<Path> created = new java.util.ArrayList<>();
    // part count cap: the per-field cap was bypassable by splitting into
    // many parts (100 x 1MB fields OOM'd a 64MB heap)
    final int maxParts = config.getFormMaxParamCount();

    try {
      // the block reader can see past a boundary into the next part's
      // headers; those bytes are pushed back instead of being discarded
      return parseBody(charset, boundary, new PushbackInputStream(is, config.getConnectionBufferSize()), results, created,
          storage, maxParts, config);
    } catch (IOException | RuntimeException | Error t) {
      // an aborted parse (truncation, the part-count cap, the total-bytes
      // cap, an IO error) must not leave its already-created files on disk
      // for the shutdown hook - repeated abuse piles them up until disk
      // exhaustion. the multicatch rethrows the
      // original (precise rethrow keeps the declared IOException-only
      // signature while preserving the exception and its stack trace)
      for (final Path p : created) {
        try {
          java.nio.file.Files.deleteIfExists(p);
        } catch (IOException ignored) {
          // best effort: a locked file stays for the exit hook
        }
        // release the exit-hook tracking too: the
        // abort left the path in CREATED_FILES with the count still up, so
        // a cap's worth of cumulative aborts quietly disabled the
        // shutdown-hook backstop for every later successful parse
        untrackForExitCleanup(p);
      }
      throw t;
    }
  }

  private static Map<String, List<Part>> parseBody(final Charset charset, final String boundary, final PushbackInputStream is,
      final Map<String, List<Part>> results, final java.util.List<Path> created, final Path storage, final int maxParts,
      final ServerConfig config) throws IOException {
    // RFC 2046: the delimiter and part headers are ASCII/ISO-8859-1 framing,
    // independent of the charset used for field values. encoding the marker
    // with the body charset (UTF-16/UTF-32) made it never match ASCII wire bytes
    final byte[] boundaryCheck = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);

    final List<String> headers = new LinkedList<>();

    logger.log(System.Logger.Level.DEBUG, () -> "reading multipart form data with boundary '%s'".formatted(boundary));
    if (skipToFirstBoundary(is, boundaryCheck, config)) {
      return results;
    }

    int partCount = 0;
    while (true) {
      if (maxParts != ServerConfig.UNLIMITED && partCount >= maxParts) {
        // checked BEFORE the file creation below: throwing after opening one
        // leaks an fd and an orphan file per abusive
        // request
        throw new IOException("multipart part count exceeds the maximum of " + maxParts);
      }
      readPartHeaders(is, headers, config.getFormMaxPartHeaderCount(), config.getFormMaxPartHeaderLineSize());
      final PartMetadata meta = parseHeaders(headers);
      final PartSink sink = openPartSink(charset, meta, results, created, storage, config);
      partCount++;
      final OutputStream os = sink.out();
      try (os) {
        copyPartData(is, boundaryCheck, os, config.getConnectionBufferSize());
      }
      sink.addToResults().run();

      // read to end of line
      final String s = readLine(StandardCharsets.ISO_8859_1, is, config.getFormMaxPartHeaderLineSize());
      if (s == null) {
        throw new IOException("truncated multipart body: EOF after boundary");
      }
      // RFC 2046 transport padding is allowed before the CRLF of the closing
      // delimiter line, so the same trim-comparison the first boundary uses
      if ("--".equals(s.trim())) {
        return results;
      }
    }
  }

  /** returns true when the body ended at the first boundary (no parts) */
  private static boolean skipToFirstBoundary(final PushbackInputStream is, final byte[] boundaryCheck,
      final ServerConfig config) throws IOException {
    int matchCount = 2; // starting at 2 allows matching non-compliant senders. rfc says CRLF is part of
                        // boundary marker
    while (true) {
      final int c = is.read();
      if (c == -1) {
        // EOF before the first boundary: the body is truncated (a
        // multipart body MUST contain the first boundary)
        throw new IOException("truncated multipart body: no boundary found");
      }
      matchCount = advanceBoundaryMatch(c, boundaryCheck, matchCount);
      if (matchCount == boundaryCheck.length) {
        // RFC 2046, the same completeness rule copyPartData enforces: what
        // follows the first boundary is optional transport padding then
        // CRLF, or the closing "--". a line that merely STARTS with the
        // boundary is preamble text - accepting it would misparse the rest
        // of the preamble as part headers
        final String tail = readLine(StandardCharsets.ISO_8859_1, is, config.getFormMaxPartHeaderLineSize());
        final int outcome = classifyBoundaryTail(tail);
        if (outcome < 0) {
          return outcome == -1;
        }
        // the forged line's CRLF was consumed by readLine, so the NEXT
        // line can only start a boundary at its "--": restart from the
        // same offset the initial scan uses for a body-opening delimiter
        matchCount = outcome;
      }
    }
  }

  private static int advanceBoundaryMatch(final int c, final byte[] boundaryCheck, final int matchCount) {
    if (c == boundaryCheck[matchCount]) {
      return matchCount + 1;
    }
    return c == boundaryCheck[0] ? 1 : 0;
  }

  /** -1 = body ended (closing delimiter), -2 = opening delimiter, 2 = forged preamble line */
  private static int classifyBoundaryTail(final String tail) {
    if (tail == null || "--".equals(tail.trim())) {
      return -1;
    }
    return tail.isBlank() ? -2 : 2;
  }

  private static void readPartHeaders(final PushbackInputStream is, final List<String> headers, final int maxPartHeaders,
      final int maxPartHeaderLineSize) throws IOException {
    headers.clear();
    int headerLineCount = 0;
    while (true) {
      final String s = readLine(StandardCharsets.ISO_8859_1, is, maxPartHeaderLineSize);
      if (s == null) {
        // EOF mid-part: returning the partial map silently
        // mispresented a cut-off upload as a valid smaller one
        throw new IOException("truncated multipart body: EOF in part headers");
      }
      if (s.isEmpty()) {
        return;
      }
      // line COUNT cap: the per-line length cap alone left an OOM
      // via millions of small header lines for one part
      if (++headerLineCount > maxPartHeaders) {
        throw new IOException("multipart part header count exceeds " + maxPartHeaders);
      }
      headers.add(s);
    }
  }

  private record PartSink(OutputStream out, Runnable addToResults) {}

  private static PartSink openPartSink(final Charset charset, final PartMetadata meta, final Map<String, List<Part>> results,
      final java.util.List<Path> created, final Path storage, final ServerConfig config) throws IOException {
    // an empty filename is what browsers send for a file input that was
    // left empty: treat it as a plain field instead of crashing the
    // whole upload in sanitizeFilename
    if (meta.filename == null || meta.filename.isEmpty()) {
      final var bos = new BoundedOutputStream(config.getFormMaxMultipartFieldSize());
      return new PartSink(bos, () -> results.computeIfAbsent(meta.name, k -> new LinkedList<>())
          .add(new Part(meta.contentType, null, bos.toString(charset), null)));
    }
    // ATOMIC creation + registration AFTER the file exists:
    // uniqueTarget's exists() probe + FileOutputStream was
    // check-then-act - two concurrent parses of the same filename could
    // open the SAME path (the second truncating the first's upload) and
    // one abort's deleteIfExists could remove the other's in-use file.
    // CREATE_NEW makes the create atomic, a collision rolls to the next
    // suffix, and created/tracking register only a file that exists
    final var opened = openUniqueTarget(storage, meta.filename, config.getConnectionBufferSize());
    created.add(opened.path());
    trackForExitCleanup(opened.path().toFile(), config.getFormMaxTrackedFileCount());
    final File file = opened.path().toFile();
    return new PartSink(opened.out(), () -> results.computeIfAbsent(meta.name, k -> new LinkedList<>())
        .add(new Part(meta.contentType, meta.filename, null, file)));
  }

  /**
   * Stream part data up to (but not including) the next boundary marker.
   * Reads and writes in blocks: a byte-at-a-time loop costs
   * two virtual calls and an output write per body byte. A boundary that
   * straddles two reads is carried into the next block instead of being
   * emitted as data.
   * @param bufferSize the read block, which is also the pushback buffer the
   *          caller sized from the same connection.bufferSize: bytes past a
   *          boundary never exceed one block, so the unread can never overflow
   */
  private static void copyPartData(final PushbackInputStream is, final byte[] boundary, final OutputStream os,
      final int bufferSize) throws IOException {
    final byte[] block = new byte[bufferSize];
    int carry = 0;
    while (true) {
      final int n = is.read(block, carry, block.length - carry);
      if (n < 0) {
        throw new IOException("truncated multipart body: EOF in part data");
      }
      if (n == 0) {
        // a zero-length read means the carried boundary filled the block, so the
        // next read could not have advanced: spinning here instead of failing was
        // reachable before parseBoundary imposed RFC 2046's 70 character cap
        throw new IOException("multipart boundary does not fit the " + block.length + " byte read block");
      }
      final int end = carry + n;
      final int[] pending = new int[1];
      final int marker = indexOfBoundary(block, end, boundary, pending);
      if (marker >= 0) {
        final int consumed = marker + boundary.length;
        if (end > consumed) {
          is.unread(block, consumed, end - consumed);
        }
        os.write(block, 0, marker);
        return;
      }
      if (pending[0] >= 0) {
        // a candidate delimiter whose padding runs to the block edge: the
        // following byte decides boundary-vs-data, so hold it (and the
        // bytes before nothing) for the next read
        os.write(block, 0, pending[0]);
        System.arraycopy(block, pending[0], block, 0, end - pending[0]);
        carry = end - pending[0];
        continue;
      }
      final int keep = Math.min(boundary.length - 1, end);
      os.write(block, 0, end - keep);
      System.arraycopy(block, end - keep, block, 0, keep);
      carry = keep;
    }
  }

  /**
   * first occurrence of a COMPLETE boundary marker in block[0..end), or -1.
   * a marker is complete only when the byte after it (skipping RFC 2046
   * transport padding) is CR or '-': a data line that merely starts with
   * the boundary must stay data, or one such line splits the part early and
   * the remainder parses as phantom parts
   * @param pending if no marker completes but one is undecided at the block
   *          edge, its start offset lands in pending[0] (else -1)
   */
  private static int indexOfBoundary(final byte[] block, final int end, final byte[] boundary, final int[] pending) {
    pending[0] = -1;
    final int last = end - boundary.length;
    for (int i = 0; i <= last; i++) {
      if (block[i] != boundary[0] || !matchesBoundary(block, i, boundary)) {
        continue;
      }
      int k = i + boundary.length;
      while (k < end && (block[k] == ' ' || block[k] == '\t')) {
        k++;
      }
      if (k == end) {
        // undecided until the next read: any later candidate would be
        // shorter still and equally undecided, so carry from here
        pending[0] = i;
        return -1;
      }
      if (block[k] == '\r' || block[k] == '-') {
        return i;
      }
      // a data byte: not a boundary, keep scanning
    }
    return -1;
  }

  /*
   * part count / total data caps: the same properties FormParser uses,
   * closing the split-into-many-parts bypass of the per-field cap
   */

  /** split Content-Disposition options on ';', respecting quoted values and backslash escapes */
  private static String[] splitOptions(final String s) {
    final List<String> out = new LinkedList<>();
    final StringBuilder cur = new StringBuilder();
    boolean quoted = false;
    int i = 0;
    while (i < s.length()) {
      final char c = s.charAt(i);
      if (quoted && c == '\\' && i + 1 < s.length()) {
        cur.append(c).append(s.charAt(++i));
      } else if (c == '"') {
        quoted = !quoted;
        cur.append(c);
      } else if (c == ';' && !quoted) {
        out.add(cur.toString());
        cur.setLength(0);
      } else {
        cur.append(c);
      }
      i++;
    }
    out.add(cur.toString());
    return out.toArray(new String[0]);
  }

  /**
   * a storage target that does not clobber an earlier part's file with
   * the same (sanitized) filename: browsers send duplicate names whenever
   * two file inputs hold same-named files
   */
  private record OpenedTarget(Path path, OutputStream out) {}

  /**
   * atomically create the storage target: probing exists() and then opening
   * a plain FileOutputStream is check-then-act across parses, so two
   * concurrent uploads of the same filename could open the SAME path (the
   * second truncating the first's
   * upload) and one abort's deleteIfExists could remove the other's
   * in-use file. CREATE_NEW fails the concurrent create instead; a
   * collision rolls to the next suffix (the same dedup naming);
   * the returned path is guaranteed to exist and be THIS parse's own
   */
  private static OpenedTarget openUniqueTarget(final Path storage, final String filename, final int bufferBytes)
      throws IOException {
    final String safe = sanitizeFilename(filename);
    final int dot = safe.lastIndexOf('.');
    final String base = dot < 0 ? safe : safe.substring(0, dot);
    final String ext = dot < 0 ? "" : safe.substring(dot);
    for (int i = 0;; i++) {
      final Path candidate;
      try {
        candidate = storage.resolve(i == 0 ? safe : base + "-" + i + ext);
      } catch (java.nio.file.InvalidPathException e) {
        throw new IOException("illegal filename in content-disposition", e);
      }
      try {
        final OutputStream out = new UnsyncedBufferedOutputStream(java.nio.file.Files.newOutputStream(candidate,
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE), bufferBytes);
        return new OpenedTarget(candidate, out);
      } catch (java.nio.file.FileAlreadyExistsException e) {
        // a concurrent parse holds this name: the next suffix
      }
    }
  }

  /**
   * extract the boundary parameter from a Content-Type header value,
   * handling quoted values (with backslash escapes), parameters containing
   * quoted semicolons and parameters following it (RFC 2046 5.1.1)
   */
  private static String parseBoundary(final String contentType) throws IOException {
    if (contentType == null) {
      throw new IOException("missing content type");
    }
    String ct = contentType.trim();
    if (ct.regionMatches(true, 0, CONTENT_TYPE_PREFIX, 0, CONTENT_TYPE_PREFIX.length())) {
      // tolerate callers that pass the whole header line instead of its value
      ct = ct.substring(CONTENT_TYPE_PREFIX.length()).trim();
    }
    final int semi = ct.indexOf(';');
    final String mediaType = (semi < 0 ? ct : ct.substring(0, semi)).trim();
    if (!mediaType.regionMatches(true, 0, MULTIPART_PREFIX, 0, MULTIPART_PREFIX.length())
        || mediaType.length() <= MULTIPART_PREFIX.length()) {
      throw new IOException("content type is not multipart: " + mediaType);
    }
    final String boundary = scanBoundaryParameter(ct, semi);
    validateBoundarySyntax(boundary);
    return boundary;
  }

  private record BoundaryParam(String name, String value, int next) {}

  private record BoundaryValue(String value, int next) {}

  private static String scanBoundaryParameter(final String ct, final int semi) throws IOException {
    int i = semi;
    while (i >= 0 && i < ct.length()) {
      final BoundaryParam param = nextBoundaryParam(ct, i);
      if (param == null) {
        return null;
      }
      if (param.name().equalsIgnoreCase("boundary")) {
        return param.value();
      }
      i = param.next();
    }
    return null;
  }

  /** returns null when no further parameter follows */
  private static BoundaryParam nextBoundaryParam(final String ct, final int semi) throws IOException {
    int i = skipWhitespace(ct, semi + 1);
    final int nameStart = i;
    while (i < ct.length() && ct.charAt(i) != '=' && ct.charAt(i) != ';') {
      i++;
    }
    final String name = ct.substring(nameStart, i).trim();
    if (i >= ct.length() || ct.charAt(i) != '=') {
      return i < ct.length() && ct.charAt(i) == ';' ? new BoundaryParam(name, null, i) : null;
    }
    final BoundaryValue parsed = parseBoundaryValue(ct, skipWhitespace(ct, i + 1));
    return new BoundaryParam(name, parsed.value(), parsed.next());
  }

  private static int skipWhitespace(final String ct, int i) {
    while (i < ct.length() && Character.isWhitespace(ct.charAt(i))) {
      i++;
    }
    return i;
  }

  private static BoundaryValue parseBoundaryValue(final String ct, int i) throws IOException {
    if (i < ct.length() && ct.charAt(i) == '"') {
      i++;
      final StringBuilder sb = new StringBuilder();
      boolean closed = false;
      while (i < ct.length()) {
        final char c = ct.charAt(i++);
        if (c == '\\' && i < ct.length()) {
          sb.append(ct.charAt(i++));
        } else if (c == '"') {
          closed = true;
          break;
        } else {
          sb.append(c);
        }
      }
      if (!closed) {
        throw new IOException("unterminated quoted boundary parameter");
      }
      return new BoundaryValue(sb.toString(), ct.indexOf(';', i));
    }
    final int start = i;
    while (i < ct.length() && ct.charAt(i) != ';') {
      i++;
    }
    return new BoundaryValue(ct.substring(start, i).trim(), i);
  }

  private static void validateBoundarySyntax(final String boundary) throws IOException {
    if (boundary == null) {
      throw new IOException("content type does not contain boundary");
    }
    if (boundary.isEmpty()) {
      throw new IOException("empty boundary parameter in content type");
    }
    // RFC 2046 5.1.1: at most 70 bchars, no trailing space
    if (boundary.length() > MAX_BOUNDARY_LENGTH) {
      throw new IOException("multipart boundary longer than " + MAX_BOUNDARY_LENGTH + " characters");
    }
    for (int k = 0; k < boundary.length(); k++) {
      final char c = boundary.charAt(k);
      final boolean ok =
          (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || "'()+_,-./:=? ".indexOf(c) >= 0;
      if (!ok) {
        throw new IOException("illegal character in multipart boundary");
      }
    }
    if (boundary.charAt(boundary.length() - 1) == ' ') {
      throw new IOException("multipart boundary must not end with a space");
    }
  }

  /**
   * sanitize a client provided filename: the stored file uses only the final
   * path component, so a malicious Content-Disposition cannot write outside
   * the storage directory. The original filename is still reported in
   * {@link Part#filename}.
   */
  private static String sanitizeFilename(final String filename) throws IOException {
    if (filename == null) {
      throw new IOException("null filename in content-disposition");
    }
    // normalize separators so both unix and windows style paths are handled
    String name = filename.replace('\\', '/');
    final int slash = name.lastIndexOf('/');
    if (slash >= 0) {
      name = name.substring(slash + 1);
    }
    if (name.isEmpty() || name.equals(".") || name.equals("..")) {
      // a client-supplied name that sanitizes to nothing is a malformed
      // upload, refused on the IOException channel (a server-fault
      // RuntimeException would log it as ours and answer 500)
      throw new IOException("illegal filename in content-disposition");
    }
    if (name.length() > 255) {
      throw new IOException("filename too long in content-disposition");
    }
    for (int i = 0; i < name.length(); i++) {
      final char c = name.charAt(i);
      if (c < 0x20 || c == 0x7f || c == ':') {
        throw new IOException("illegal character in filename");
      }
    }
    String base = name;
    final int dot = name.indexOf('.');
    if (dot >= 0) {
      base = name.substring(0, dot);
    }
    base = base.trim().toUpperCase(java.util.Locale.ROOT);
    if (base.equals("CON") || base.equals("PRN") || base.equals("AUX") || base.equals("NUL") || (base.length() == 4
        && (base.startsWith("COM") || base.startsWith("LPT")) && base.charAt(3) >= '1' && base.charAt(3) <= '9')) {
      throw new IOException("reserved filename in content-disposition");
    }
    return name;
  }

  private static PartMetadata parseHeaders(final List<String> headers) {
    String name = null;
    String filename = null;
    String contentType = null;
    for (final var header : headers) {
      final String[] parts = header.split(":", 2);
      if (parts.length < 2) {
        // malformed part header line without a colon: skip it rather
        // than failing the whole upload with an ArrayIndexOutOfBoundsException
        logger.log(System.Logger.Level.DEBUG, () -> "ignoring malformed multipart part header '%s'".formatted(header));
        continue;
      }
      if ("content-disposition".equalsIgnoreCase(parts[0])) {
        final NameAndFilename parsed = parseDisposition(parts[1]);
        name = parsed.name();
        filename = parsed.filename();
      } else if ("content-type".equalsIgnoreCase(parts[0])) {
        contentType = parts[1].trim();
      }
    }
    return new PartMetadata(contentType, name, filename);
  }

  private record NameAndFilename(String name, String filename) {}

  private static NameAndFilename parseDisposition(final String raw) {
    // quote-aware split: a plain split(";") cut values containing
    // ';' (filename="a;b.txt") mid-value, so the filename was
    // never extracted and the part was misclassified
    String name = null;
    String filename = null;
    String filenameStar = null;
    for (final var option : splitOptions(raw)) {
      final int eq = option.indexOf('=');
      if (eq > 0) {
        final String key = option.substring(0, eq).trim();
        final String value = parseOptionValue(option.substring(eq + 1).trim());
        if (value != null) {
          if ("name".equalsIgnoreCase(key)) {
            name = value;
          } else if ("filename".equalsIgnoreCase(key)) {
            filename = value;
          } else if ("filename*".equalsIgnoreCase(key)) {
            filenameStar = decodeExtendedValue(value);
          }
        }
      }
    }
    return new NameAndFilename(name, filenameStar != null ? filenameStar : filename);
  }

  /** parse a Content-Disposition parameter value: quoted with escapes, or bare token */
  private static String parseOptionValue(final String raw) {
    if (raw.isEmpty()) {
      return "";
    }
    if (raw.charAt(0) != '"') {
      return raw;
    }
    final StringBuilder sb = new StringBuilder();
    boolean closed = false;
    int i = 1;
    while (i < raw.length()) {
      final char c = raw.charAt(i);
      if (c == '\\' && i + 1 < raw.length()) {
        sb.append(raw.charAt(++i));
      } else if (c == '"') {
        closed = true;
        break;
      } else {
        sb.append(c);
      }
      i++;
    }
    return closed ? sb.toString() : null;
  }

  /** RFC 5987 extended parameter value: charset'lang'percent-encoded */
  private static String decodeExtendedValue(final String value) {
    final int q1 = value.indexOf('\'');
    final int q2 = q1 < 0 ? -1 : value.indexOf('\'', q1 + 1);
    if (q2 < 0) {
      return value;
    }
    String charsetName = value.substring(0, q1).trim();
    if (charsetName.isEmpty()) {
      charsetName = "UTF-8";
    }
    java.nio.charset.Charset charset;
    try {
      charset = java.nio.charset.Charset.forName(charsetName);
    } catch (IllegalArgumentException e) {
      charset = StandardCharsets.UTF_8;
    }
    final String encoded = value.substring(q2 + 1);
    final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
    int i = 0;
    while (i < encoded.length()) {
      final char c = encoded.charAt(i);
      if (c == '%' && i + 2 < encoded.length()) {
        final int hi = Character.digit(encoded.charAt(i + 1), 16);
        final int lo = Character.digit(encoded.charAt(i + 2), 16);
        if (hi >= 0 && lo >= 0) {
          bytes.write((hi << 4) | lo);
          i += 3;
          continue;
        }
      }
      final byte[] raw = String.valueOf(c).getBytes(charset);
      bytes.write(raw, 0, raw.length);
      i++;
    }
    return bytes.toString(charset);
  }

  /**
   * an InputStream that fails once more than {@code maxTotal} bytes have been
   * read: the total cap covers EVERY byte of the body (the preamble scan,
   * part headers, and part data) - a data-only cap lets a boundary-less body
   * stream unbounded preamble bytes underneath it. {@code maxTotal} of -1
   * (ServerConfig.UNLIMITED) disables the cap
   */
  private static final class BoundedInputStream extends InputStream {

    /** delegate. */
    private final InputStream delegate;

    /** maxTotal. */
    private final long maxTotal;

    /** total. */
    private long total;

    BoundedInputStream(final InputStream delegate, final long maxTotal) {
      super();
      this.delegate = delegate;
      this.maxTotal = maxTotal;
    }

    @Override
    public int read() throws IOException {
      final int c = delegate.read();
      if (c >= 0) {
        count(1);
      }
      return c;
    }

    @Override
    public int read(final byte[] b, final int off, final int len) throws IOException {
      final int n = delegate.read(b, off, len);
      if (n > 0) {
        count(n);
      }
      return n;
    }

    private void count(final int n) throws IOException {
      total += n;
      if (maxTotal != ServerConfig.UNLIMITED && total > maxTotal) {
        throw new IOException("multipart body exceeds the configured maximum of " + maxTotal + " bytes");
      }
    }

  }

  /** an OutputStream that fails once more than limit bytes have been written */
  private static final class BoundedOutputStream extends OutputStream {

    /** ByteArrayOutputStream. */
    private final ByteArrayOutputStream delegate = new ByteArrayOutputStream();

    /** limit. */
    private final long limit;

    /** count. */
    private long count;

    BoundedOutputStream(final long limit) {
      super();
      this.limit = limit;
    }

    /** {@inheritDoc} - writes into the part's backing file */
    @Override
    public void write(final int b) throws IOException {
      check(1);
      delegate.write(b);
    }

    /** {@inheritDoc} - writes into the part's backing file */
    @Override
    public void write(final byte[] b, final int off, final int len) throws IOException {
      check(len);
      delegate.write(b, off, len);
    }

    private void check(final int n) throws IOException {
      count += n;
      if (limit != ServerConfig.UNLIMITED && count > limit) {
        throw new IOException("non-file form field exceeds the limit of " + limit + " bytes");
      }
    }

    String toString(final Charset charset) {
      return delegate.toString(charset);
    }

  }

  /**
   * part header line cap: unbounded lines OOM'd the JVM (64MB heap died to one
   * 64MB header line), so it comes from form.maxPartHeaderLineSize, which is
   * the longest line - in content bytes, terminators excluded - this returns
   */
  private static String readLine(final Charset charset, final InputStream is, final int maxLine) throws IOException {
    // per-line cap: part header lines were unbounded, so a client
    // streaming an endless line (no LF) OOM'd the JVM (the per-field
    // byte cap only guards part DATA)
    final ByteArrayOutputStream bos = new ByteArrayOutputStream();
    boolean prevCR = false;
    while (true) {
      final int c = is.read();
      if (c == -1) {
        return atEof(bos, charset);
      }
      switch (c) {
        case '\r' -> prevCR = true;
        case '\n' -> {
          if (prevCR) {
            return bos.toString(charset);
          }
          bos.write(c);
        }
        default -> {
          if (prevCR) {
            bos.write('\r');
            prevCR = false;
          }
          bos.write(c);
          // the bound is tested where the byte lands, not before the read: a
          // check ahead of it accepted maxLine + 1 bytes and the refusal
          // named a limit one byte narrower than the one actually enforced
          if (bos.size() > maxLine) {
            throw new IOException("multipart part header line too long (limit " + maxLine + " bytes)");
          }
        }
      }
    }
  }

  private static String atEof(final ByteArrayOutputStream bos, final Charset charset) {
    return bos.size() > 0 ? bos.toString(charset) : null;
  }

  private static boolean matchesBoundary(final byte[] block, final int i, final byte[] boundary) {
    int j = 1;
    while (j < boundary.length && block[i + j] == boundary[j]) {
      j++;
    }
    return j == boundary.length;
  }

}
