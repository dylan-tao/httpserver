package com.beeico.bixi.extras;

import com.beeico.bixi.api.ServerConfig;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.beeico.bixi.internal.UnsyncedBufferedInputStream;
import com.beeico.bixi.internal.UnsyncedBufferedOutputStream;

/**
 * parse multipart form data
 */
public class MultipartFormParser {

  static final System.Logger logger = System.getLogger("com.beeico.bixi.MultipartFormParser");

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

  private static final java.util.concurrent.atomic.AtomicInteger trackedFileCount =
      new java.util.concurrent.atomic.AtomicInteger();

  private static final java.util.concurrent.atomic.AtomicBoolean CLEANUP_HOOK_REGISTERED =
      new java.util.concurrent.atomic.AtomicBoolean();

  private static void trackForExitCleanup(File file, int maxTrackedFiles) {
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
  private static void untrackForExitCleanup(Path p) {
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
   */
  public static Map<String, List<Part>> parse(String encoding, String contentType, InputStream is, Path storage)
      throws IOException {
    return parse(encoding, contentType, is, storage, ServerConfig.defaults());
  }

  /** parse with the effective per-server configuration */
  public static Map<String, List<Part>> parse(String encoding, String contentType, InputStream is, Path storage,
      ServerConfig config) throws IOException {
    // the charset name arrives on the client's Content-Type: an unsupported
    // one is client input, so it leaves on the IOException (4xx) channel
    // rather than as an UnsupportedCharsetException 500
    Charset charset;
    if (encoding == null) {
      charset = StandardCharsets.ISO_8859_1;
    } else {
      try {
        charset = Charset.forName(encoding);
      } catch (IllegalArgumentException bad) {
        throw new IOException("unsupported multipart charset: " + encoding, bad);
      }
    }

    String boundary = parseBoundary(contentType);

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

    Map<String, List<Part>> results = new HashMap<>();
    // files this parse already created: an aborted parse never returns
    // results, so its files are nobody's responsibility - they are deleted
    // on the way out (the exit-hook tracking stays as a backstop for
    // files created before the cleanup existed, and for crashes)
    java.util.List<Path> created = new java.util.ArrayList<>();
    // part count cap: the per-field cap was bypassable by splitting into
    // many parts (100 x 1MB fields OOM'd a 64MB heap)
    int maxParts = config.getFormMaxParamCount();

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
      for (Path p : created) {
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

  private static Map<String, List<Part>> parseBody(Charset charset, String boundary, PushbackInputStream is,
      Map<String, List<Part>> results, java.util.List<Path> created, Path storage, int maxParts, ServerConfig config)
      throws IOException {
    int partCount = 0;
    // the CRLF is considered part of the boundary
    byte[] boundaryCheck = ("\r\n--" + boundary).getBytes(charset);

    List<String> headers = new LinkedList<>();

    logger.log(System.Logger.Level.DEBUG, () -> "reading multipart form data with boundary '%s'".formatted(boundary));

    // read until boundary found
    int matchCount = 2; // starting at 2 allows matching non-compliant senders. rfc says CRLF is part of
                        // boundary marker
    while (true) {
      int c = is.read();
      if (c == -1) {
        // EOF before the first boundary: the body is truncated (a
        // multipart body MUST contain the first boundary)
        throw new IOException("truncated multipart body: no boundary found");
      }
      if (c == boundaryCheck[matchCount]) {
        matchCount++;
        if (matchCount == boundaryCheck.length) {
          // RFC 2046, the same completeness rule copyPartData enforces: what
          // follows the first boundary is optional transport padding then
          // CRLF, or the closing "--". a line that merely STARTS with the
          // boundary is preamble text - accepting it would misparse the rest
          // of the preamble as part headers
          String tail = readLine(charset, is, config.getFormMaxPartHeaderLineSize());
          if (tail == null || "--".equals(tail.trim())) {
            return results;
          }
          if (tail.isBlank()) {
            break;
          }
          // the forged line's CRLF was consumed by readLine, so the NEXT
          // line can only start a boundary at its "--": restart from the
          // same offset the initial scan uses for a body-opening delimiter
          matchCount = 2;
          continue;
        }
      } else {
        matchCount = 0;
        if (c == boundaryCheck[matchCount]) {
          matchCount++;
        }
      }
    }

    while (true) {
      String s;
      if (maxParts != ServerConfig.UNLIMITED && partCount >= maxParts) {
        // checked BEFORE the file creation below: throwing after opening one
        // leaks an fd and an orphan file per abusive
        // request
        throw new IOException("multipart part count exceeds the maximum of " + maxParts);
      }

      // read part headers until blank line
      headers.clear();

      int headerLineCount = 0;
      int maxPartHeaders = config.getFormMaxPartHeaderCount();
      int maxPartHeaderLineSize = config.getFormMaxPartHeaderLineSize();
      while (true) {
        s = readLine(charset, is, maxPartHeaderLineSize);
        if (s == null) {
          // EOF mid-part: returning the partial map silently
          // mispresented a cut-off upload as a valid smaller one
          throw new IOException("truncated multipart body: EOF in part headers");
        }
        if ("".equals(s)) {
          break;
        }
        // line COUNT cap: the per-line length cap alone left an OOM
        // via millions of small header lines for one part
        if (++headerLineCount > maxPartHeaders) {
          throw new IOException("multipart part header count exceeds " + maxPartHeaders);
        }
        headers.add(s);
      }

      // read part data - need to detect end of part
      PartMetadata meta = parseHeaders(headers);

      Runnable addToResults;
      OutputStream os;
      // an empty filename is what browsers send for a file input that was
      // left empty: treat it as a plain field instead of crashing the
      // whole upload in sanitizeFilename
      if (meta.filename == null || meta.filename.isEmpty()) {
        var bos = new BoundedOutputStream(config.getFormMaxMultipartFieldSize());
        os = bos;
        addToResults = () -> results.computeIfAbsent(meta.name, k -> new LinkedList<Part>())
            .add(new Part(meta.contentType, null, bos.toString(charset), null));
      } else {
        // ATOMIC creation + registration AFTER the file exists:
        // uniqueTarget's exists() probe + FileOutputStream was
        // check-then-act - two concurrent parses of the same filename could
        // open the SAME path (the second truncating the first's upload) and
        // one abort's deleteIfExists could remove the other's in-use file.
        // CREATE_NEW makes the create atomic, a collision rolls to the next
        // suffix, and created/tracking register only a file that exists
        var opened = openUniqueTarget(storage, meta.filename, config.getConnectionBufferSize());
        created.add(opened.path());
        trackForExitCleanup(opened.path().toFile(), config.getFormMaxTrackedFileCount());
        os = opened.out();
        File file = opened.path().toFile();
        addToResults = () -> results.computeIfAbsent(meta.name, k -> new LinkedList<Part>())
            .add(new Part(meta.contentType, meta.filename, null, file));
      }

      partCount++;

      try (os) {
        copyPartData(is, boundaryCheck, os, config.getConnectionBufferSize());
      }

      addToResults.run();

      // read to end of line
      s = readLine(charset, is, config.getFormMaxPartHeaderLineSize());
      // RFC 2046 transport padding is allowed before the CRLF of the closing
      // delimiter line, so the same trim-comparison the first boundary uses
      if ("--".equals(s.trim())) {
        return results;
      }
    }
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
  private static void copyPartData(PushbackInputStream is, byte[] boundary, OutputStream os, int bufferSize)
      throws IOException {
    byte[] block = new byte[bufferSize];
    int carry = 0;
    while (true) {
      int n = is.read(block, carry, block.length - carry);
      if (n < 0) {
        throw new IOException("truncated multipart body: EOF in part data");
      }
      if (n == 0) {
        // a zero-length read means the carried boundary filled the block, so the
        // next read could not have advanced: spinning here instead of failing was
        // reachable before parseBoundary imposed RFC 2046's 70 character cap
        throw new IOException("multipart boundary does not fit the " + block.length + " byte read block");
      }
      int end = carry + n;
      int[] pending = new int[1];
      int marker = indexOfBoundary(block, end, boundary, pending);
      if (marker >= 0) {
        int consumed = marker + boundary.length;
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
      int keep = Math.min(boundary.length - 1, end);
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
  private static int indexOfBoundary(byte[] block, int end, byte[] boundary, int[] pending) {
    pending[0] = -1;
    int last = end - boundary.length;
    for (int i = 0; i <= last; i++) {
      if (block[i] != boundary[0]) {
        continue;
      }
      int j = 1;
      while (j < boundary.length && block[i + j] == boundary[j]) {
        j++;
      }
      if (j < boundary.length) {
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

  /**
   * part count / total data caps: the same properties FormParser uses,
   * closing the split-into-many-parts bypass of the per-field cap
   */
  // leading \s* (not \s): "form-data;name=\"f\"" (no space after the
  // semicolon, legal per RFC 6266) must still match
  private static final Pattern optionPattern = Pattern.compile("\\s*(?<key>[^=\\s\"]+)\\s*=\\s*\"(?<value>.*)\"");

  /** split Content-Disposition options on ';', respecting quoted values */
  private static String[] splitOptions(String s) {
    List<String> out = new LinkedList<>();
    StringBuilder cur = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '"') {
        quoted = !quoted;
        cur.append(c);
      } else if (c == ';' && !quoted) {
        out.add(cur.toString());
        cur.setLength(0);
      } else {
        cur.append(c);
      }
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
  private static OpenedTarget openUniqueTarget(Path storage, String filename, int bufferBytes) throws IOException {
    String safe = sanitizeFilename(filename);
    int dot = safe.lastIndexOf('.');
    String base = dot < 0 ? safe : safe.substring(0, dot);
    String ext = dot < 0 ? "" : safe.substring(dot);
    for (int i = 0;; i++) {
      Path candidate = storage.resolve(i == 0 ? safe : base + "-" + i + ext);
      try {
        OutputStream out = new UnsyncedBufferedOutputStream(java.nio.file.Files.newOutputStream(candidate,
            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE), bufferBytes);
        return new OpenedTarget(candidate, out);
      } catch (java.nio.file.FileAlreadyExistsException e) {
        // a concurrent parse holds this name: the next suffix
      }
    }
  }

  /** RFC 2046 5.1.1: 1*69 bcharsnospace / bchars, so at most 70 characters */
  private static final int MAX_BOUNDARY_LENGTH = 70;

  /**
   * extract the boundary parameter from a Content-Type header value,
   * handling quoted values and parameters following it
   * (RFC 2046 section 5.1.1)
   */
  private static final java.util.regex.Pattern BOUNDARY_PATTERN = java.util.regex.Pattern.compile("(?i)(?:^|[;\\s])boundary=");

  private static String parseBoundary(String contentType) throws IOException {
    // case-insensitive parameter name with a word boundary: a bare indexOf
    // matches "xboundary=" (grabbing the wrong value) and misses
    // "BOUNDARY=" (RFC 2045 parameter names are case-insensitive)
    java.util.regex.Matcher m = BOUNDARY_PATTERN.matcher(contentType);
    if (!m.find()) {
      // a malformed Content-Type is CLIENT input: IOException, the channel
      // the enclosing parse already declares, not a runtime surprise the
      // caller's catch (IOException) never sees
      throw new IOException("content type does not contain boundary");
    }
    int idx = m.end() - "boundary=".length();
    if (idx < 0) {
      throw new IOException("content type does not contain boundary");
    }
    int start = idx + "boundary=".length();
    boolean quoted = start < contentType.length() && contentType.charAt(start) == '"';
    if (quoted) {
      start++;
    }
    int end = start;
    while (end < contentType.length()) {
      char c = contentType.charAt(end);
      if (quoted) {
        if (c == '"') {
          break;
        }
      } else if (c == ';' || c == ' ' || c == '\t' || c == '\r' || c == '\n') {
        break;
      }
      end++;
    }
    String boundary = contentType.substring(start, end);
    if (boundary.isEmpty()) {
      throw new IOException("empty boundary parameter in content type");
    }
    // RFC 2046 5.1.1 caps a boundary at 70 characters, and that cap is what the
    // copy loop relies on: it carries a boundary straddling two reads inside one
    // read block, which needs the whole "\r\n--" + boundary marker (the prefix is
    // added by the caller) shorter than connection.bufferSize. Even where the
    // charset widens each character, 70 of them stay under the key's 512b floor.
    // An over-long value is not a legal boundary, so refusing it here beats
    // refusing a byte sequence that filled the block
    if (boundary.length() > MAX_BOUNDARY_LENGTH) {
      throw new IOException("multipart boundary longer than " + MAX_BOUNDARY_LENGTH + " characters");
    }
    return boundary;
  }

  /**
   * sanitize a client provided filename: the stored file uses only the final
   * path component, so a malicious Content-Disposition cannot write outside
   * the storage directory. The original filename is still reported in
   * {@link Part#filename}.
   */
  private static String sanitizeFilename(String filename) throws IOException {
    if (filename == null) {
      throw new IOException("null filename in content-disposition");
    }
    // normalize separators so both unix and windows style paths are handled
    String name = filename.replace('\\', '/');
    int slash = name.lastIndexOf('/');
    if (slash >= 0) {
      name = name.substring(slash + 1);
    }
    if (name.isEmpty() || name.equals(".") || name.equals("..")) {
      // a client-supplied name that sanitizes to nothing is a malformed
      // upload, refused on the IOException channel (a server-fault
      // RuntimeException would log it as ours and answer 500)
      throw new IOException("illegal filename in content-disposition");
    }
    return name;
  }

  private static PartMetadata parseHeaders(List<String> headers) {
    String name = null;
    String filename = null;
    String contentType = null;
    for (var header : headers) {
      String[] parts = header.split(":", 2);
      if (parts.length < 2) {
        // malformed part header line without a colon: skip it rather
        // than failing the whole upload with an ArrayIndexOutOfBoundsException
        logger.log(System.Logger.Level.DEBUG, () -> "ignoring malformed multipart part header '%s'".formatted(header));
        continue;
      }
      if ("content-disposition".equalsIgnoreCase(parts[0])) {
        // quote-aware split: a plain split(";") cut values containing
        // ';' (filename="a;b.txt") mid-value, so the filename was
        // never extracted and the part was misclassified
        String[] options = splitOptions(parts[1]);
        for (var option : options) {
          Matcher m = optionPattern.matcher(option);
          if (m.matches()) {
            String key = m.group("key");
            String value = m.group("value");
            if ("name".equals(key)) {
              name = value;
            }
            if ("filename".equals(key)) {
              filename = value;
            }
          }
        }

      } else if ("content-type".equalsIgnoreCase(parts[0])) {
        contentType = parts[1].trim();
      }
    }
    return new PartMetadata(contentType, name, filename);
  }

  /**
   * an InputStream that fails once more than {@code maxTotal} bytes have been
   * read: the total cap covers EVERY byte of the body (the preamble scan,
   * part headers, and part data) - a data-only cap lets a boundary-less body
   * stream unbounded preamble bytes underneath it. {@code maxTotal} of -1
   * (ServerConfig.UNLIMITED) disables the cap
   */
  private static final class BoundedInputStream extends InputStream {

    private final InputStream delegate;

    private final long maxTotal;

    private long total;

    BoundedInputStream(InputStream delegate, long maxTotal) {
      this.delegate = delegate;
      this.maxTotal = maxTotal;
    }

    @Override
    public int read() throws IOException {
      int c = delegate.read();
      if (c >= 0) {
        count(1);
      }
      return c;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int n = delegate.read(b, off, len);
      if (n > 0) {
        count(n);
      }
      return n;
    }

    private void count(int n) throws IOException {
      total += n;
      if (maxTotal != ServerConfig.UNLIMITED && total > maxTotal) {
        throw new IOException("multipart body exceeds the configured maximum of " + maxTotal + " bytes");
      }
    }

  }

  /** an OutputStream that fails once more than limit bytes have been written */
  private static final class BoundedOutputStream extends OutputStream {

    private final ByteArrayOutputStream delegate = new ByteArrayOutputStream();

    private final long limit;

    private long count;

    BoundedOutputStream(long limit) {
      this.limit = limit;
    }

    /** {@inheritDoc} - writes into the part's backing file */
    @Override
    public void write(int b) throws IOException {
      check(1);
      delegate.write(b);
    }

    /** {@inheritDoc} - writes into the part's backing file */
    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      check(len);
      delegate.write(b, off, len);
    }

    private void check(int n) throws IOException {
      count += n;
      if (limit != ServerConfig.UNLIMITED && count > limit) {
        throw new IOException("non-file form field exceeds the limit of " + limit + " bytes");
      }
    }

    String toString(Charset charset) {
      return delegate.toString(charset);
    }

  }

  /**
   * part header line cap: unbounded lines OOM'd the JVM (64MB heap died to one
   * 64MB header line), so it comes from form.maxPartHeaderLineSize, which is
   * the longest line - in content bytes, terminators excluded - this returns
   */
  private static String readLine(Charset charset, InputStream is, int maxLine) throws IOException {
    // per-line cap: part header lines were unbounded, so a client
    // streaming an endless line (no LF) OOM'd the JVM (the per-field
    // byte cap only guards part DATA)
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    boolean prevCR = false;
    while (true) {
      int c = is.read();
      if (c == -1) {
        if (bos.size() > 0) {
          return bos.toString(charset);
        }
        return null;
      }
      if (c == '\r') {
        prevCR = true;
      } else if (c == '\n') {
        if (prevCR) {
          return bos.toString(charset);
        } else {
          bos.write(c);
        }
      } else {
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
