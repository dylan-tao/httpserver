package com.beeico.bixi.http2.hpack;

import com.beeico.bixi.api.internal.ExactHeaderNameSet;
import com.beeico.bixi.api.internal.OpenAddressingTable;
import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * container for emitted HeaderField from field block decoding. Many of the rules of valid
 * headers require multi-field inspection, so aggregating and validating at the end is an easier
 * design
 */
public class HeaderFieldValidator implements Iterable<HeaderField> {

  /** PSEUDO_SCHEME. */
  private static final String PSEUDO_SCHEME = ":scheme";

  /** PSEUDO_AUTHORITY. */
  private static final String PSEUDO_AUTHORITY = ":authority";

  /** PSEUDO_METHOD. */
  private static final String PSEUDO_METHOD = ":method";

  /** PSEUDO_PATH. */
  private static final String PSEUDO_PATH = ":path";

  /** prohibitedHeaderFields. */
  private static final ExactHeaderNameSet prohibitedHeaderFields =
      ExactHeaderNameSet.of("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade");

  /** requiredHeaderFields. */
  private static final ExactHeaderNameSet requiredHeaderFields =
      ExactHeaderNameSet.of(PSEUDO_PATH, PSEUDO_METHOD, PSEUDO_SCHEME);

  /** pseudoHeadersIn. */
  private static final ExactHeaderNameSet pseudoHeadersIn =
      ExactHeaderNameSet.of(PSEUDO_AUTHORITY, PSEUDO_METHOD, PSEUDO_PATH, PSEUDO_SCHEME);

  /** fields. */
  private final List<HeaderField> fields = new ArrayList<>();

  /** String. */
  private final OpenAddressingTable<String, HeaderField> pseudoHeaders = new OpenAddressingTable<>(8);

  /** hasNonPseudoHeader. */
  private boolean hasNonPseudoHeader;

  /** per-connection field pool: steady-state requests reuse these objects */
  private final List<HeaderField> fieldPool = new ArrayList<>();

  /** poolIndex. */
  private int poolIndex;

  /**
   * decoded-field size limit (our advertised SETTINGS_MAX_HEADER_LIST_SIZE):
   * name + value octets + 32 per field, counted AFTER decoding. non-positive =
   * unlimited (ServerConfig.UNLIMITED for a configured value). the compressed-block byte cap alone does not bound this - a
   * field that compresses to a few bytes may decode to megabytes
   */
  private final int maxListBytes;

  /** running decoded size of the fields accepted so far */
  private long decodedBytes;

  /**
   * the first field-validation violation, recorded instead of thrown
   * mid-block. RFC 9113 8.3.1 makes a malformed request a STREAM error, but
   * throwing from addHeaderField aborts the HPACK decode and leaves the rest
   * of the block unconsumed - the dynamic table is connection-wide state, so
   * the desync turns one bad stream into COMPRESSION_ERROR on every later
   * request of the connection. validate() surfaces it once the block is done
   */
  private Http2Exception violation;

  /** first Content-Length seen in the block, to catch a conflicting duplicate */
  private String contentLength;

  /** HeaderFieldValidator. */
  public HeaderFieldValidator() {
    this(0);
  }

  /** @param maxListBytes the decoded size limit; non-positive disables the check */
  public HeaderFieldValidator(final int maxListBytes) {
    this.maxListBytes = maxListBytes;
  }

  /**
   * add a HeaderField to the collection performing any per field validation
   */
  public void addHeaderField(final HeaderField source) {
    if (!validateSyntax(source) || !validateContentLength(source)) {
      return;
    }
    if (!source.isPseudoHeader()) {
      hasNonPseudoHeader = true;
    }
    if (source.isPseudoHeader() && hasNonPseudoHeader) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "pseudo-header fields must appear before regular header fields");
      return;
    }
    final HeaderField field = borrowField(source);
    if (!validateFieldBudget(field) || !validatePseudoDuplicate(field)) {
      return;
    }
    fields.add(field);
  }

  /** returns true when the field name/value and prohibitions are all legal */
  private boolean validateSyntax(final HeaderField source) {
    // RFC 9113 8.3.1: a field name is a token. checked here, not mid-decode,
    // so an illegal name becomes a stream-scoped violation while the header
    // block finishes decoding and the dynamic table stays in sync
    if (!isFieldNameToken(source.getName())) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "illegal field name " + source.getName());
      return false;
    }
    // RFC 9113 8.3.1: a field value must not contain CR, LF or NUL.
    // HeaderMap.addNormalized() would throw IllegalArgumentException on
    // CR/LF (not an Http2Exception), which escapes the stream-scoped
    // error path and GOAWAYs the whole connection - collateral damage to
    // every other multiplexed stream. Record it as a stream PROTOCOL_ERROR
    // here so validate() resets only the offending stream.
    if (!isValidFieldValue(source.getValue())) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "illegal field value");
      return false;
    }
    if (source.isPseudoHeader() && !pseudoHeadersIn.contains(source.getName())) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "invalid pseudo header " + source.getName());
      return false;
    }
    // RFC 9110 5.6.2 via RFC 9113 8.3.1: :method is a token. h1 enforces
    // this; without the same check h2 accepts a method carrying spaces or
    // other non-token bytes, a cross-protocol routing differential.
    if (PSEUDO_METHOD.equals(source.getName()) && !isTokenValue(source.getValue())) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "invalid :method value");
      return false;
    }
    if (prohibitedHeaderFields.contains(source.getName())) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "prohibited header field " + source.getName());
      return false;
    }
    if (source.getName().equals("te") && !source.getValue().equals("trailers")) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "prohibited header field " + source.getName());
      return false;
    }
    return true;
  }

  /** returns true when Content-Length (if present) is a valid 1*DIGIT that fits in a long */
  private boolean validateContentLength(final HeaderField source) {
    // RFC 9110 6.3.5 via RFC 9113 8.3.1: duplicated Content-Length is a
    // malformed request. the first value is the one the body accounting used
    // to trust, so a second different value is a request-smuggling
    // differential between this server and anything in front of it
    if (!source.getName().equals("content-length")) {
      return true;
    }
    final String cl = source.getValue();
    // RFC 9112 6.3 / RFC 9113 8.3.1: Content-Length is 1*DIGIT. h1
    // already rejects non-digits via isDigits(); Long.parseLong in
    // Http2Stream.parseExpectedSize instead accepts "-1"/"+1", and
    // -1 is the "not declared" sentinel - a negative value silently
    // skips the RFC 9113 8.1.2.6 consistency check. h2 must agree with
    // h1 or the two paths become a request-smuggling differential.
    if (!isDigits(cl)) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "invalid content-length value");
      return false;
    }
    // a value that fits 1*DIGIT but overflows long would make
    // Http2Stream.parseExpectedSize return its -2 sentinel, silently
    // skipping the immediate DATA-over-length check and handing body
    // bytes to the handler. Reject at decode as a stream error.
    try {
      Long.parseLong(cl);
    } catch (NumberFormatException overflow) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "content-length out of range");
      return false;
    }
    if (contentLength == null) {
      contentLength = cl;
    } else if (!contentLength.equals(cl)) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "conflicting content-length values");
      return false;
    }
    return true;
  }

  private boolean validateFieldBudget(final HeaderField field) {
    if (maxListBytes > 0) {
      // long accumulation: an int sum of attacker-chosen field sizes can
      // wrap negative and permanently bypass the decoded-list budget
      decodedBytes += (long) HpackContext.utf8Length(field.getName())
          + (field.getValue() == null ? 0 : HpackContext.utf8Length(field.getValue())) + 32;
      if (decodedBytes > maxListBytes) {
        recordViolation(Http2ErrorCode.ENHANCE_YOUR_CALM, "decoded header list exceeds " + maxListBytes + " bytes");
        return false;
      }
    }
    return true;
  }

  private boolean validatePseudoDuplicate(final HeaderField field) {
    if (!field.isPseudoHeader()) {
      return true;
    }
    final HeaderField previous = pseudoHeaders.put(field.getName(), field);
    // RFC 9113 8.3: every request pseudo-header appears at most once. the
    // required trio is caught by validate() either way, but a duplicated
    // :authority is the smuggling differential this must not serve: the
    // routing here reads the FIRST value, a front entity that trusts the
    // last sends the same bytes to another site
    if (previous != null && (requiredHeaderFields.contains(field.getName()) || PSEUDO_AUTHORITY.equals(field.getName()))) {
      recordViolation(Http2ErrorCode.PROTOCOL_ERROR, "invalid duplicate header " + field.getName());
      return false;
    }
    return true;
  }

  /** keep the first violation: it is the client's actual mistake */
  private void recordViolation(final Http2ErrorCode code, final String message) {
    if (violation == null) {
      violation = new Http2Exception(code, message);
    }
  }

  private HeaderField borrowField(final HeaderField source) {
    final HeaderField field;
    if (poolIndex < fieldPool.size()) {
      field = fieldPool.get(poolIndex);
    } else {
      field = new HeaderField();
      fieldPool.add(field);
    }
    poolIndex++;
    field.setName(source.name, source.normalizedName);
    field.setValue(source.value);
    return field;
  }

  /**
   * true when the value carries no content after stripping HTTP OWS
   * (SP/HTAB, RFC 9110 5.5). avoids String.trim()'s temp String on every
   * required-pseudo-header check in validate().
   */
  private static boolean isEmpty(final String s) {
    if (s == null) {
      return true;
    }
    for (int i = 0; i < s.length(); i++) {
      final char c = s.charAt(i);
      if (c != ' ' && c != '\t') {
        return false;
      }
    }
    return true;
  }

  /** RFC 9112 3.2.6 token. a leading ':' is the pseudo-header sigil, not a name byte */
  private static boolean isFieldNameToken(final String name) {
    if (name == null || name.isEmpty()) {
      return false;
    }
    final int start = name.charAt(0) == ':' ? 1 : 0;
    if (name.length() == start) {
      return false;
    }
    for (int i = start; i < name.length(); i++) {
      if (!isTokenChar(name.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  private static boolean isTokenChar(final char c) {
    if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
      return true;
    }
    return "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
  }

  /** RFC 9110 5.6.2 token: non-empty 1*tchar */
  private static boolean isTokenValue(final String value) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    for (int i = 0; i < value.length(); i++) {
      if (!isTokenChar(value.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  /** RFC 9113 8.3.1: field values must not contain CR, LF or NUL */
  private static boolean isValidFieldValue(final String v) {
    if (v == null) {
      return true; // null values are skipped by the caller
    }
    for (int i = 0; i < v.length(); i++) {
      final char c = v.charAt(i);
      if (c == '\r' || c == '\n' || c == 0) {
        return false;
      }
    }
    return true;
  }

  private static boolean isHex(final char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
  }

  /** RFC 9110 1*DIGIT: 非空且每个字符都是 ASCII 数字 */
  private static boolean isDigits(final String s) {
    if (s == null || s.isEmpty()) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      final char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  /**
   * recycle this container for the next request on the same (reader)
   * thread: drops the field list and the pseudo-header map. the
   * per-connection scratch pattern mirrors h1's HEADER_TABLE - the
   * retained ArrayList capacity converges to this connection's request
   * header count, so steady-state requests stop allocating the list
   * (JFR: 22.9MB/30k through HeaderFieldValidator + the decode list copy)
   */
  public void reset() {
    fields.clear();
    pseudoHeaders.clear();
    hasNonPseudoHeader = false;
    poolIndex = 0;
    decodedBytes = 0;
    violation = null;
    contentLength = null;
  }

  @Override
  public Iterator<HeaderField> iterator() {
    return fields.iterator();
  }

  /**
   * perform the multi-field validation of the collection of header fields
   */
  public void validate() throws Http2Exception {
    if (violation != null) {
      throw violation;
    }
    final HeaderField methodField = pseudoHeaders.get(PSEUDO_METHOD);
    validateRequiredPseudoHeaders(methodField);
    validatePathOrigin(methodField);
  }

  private void validateRequiredPseudoHeaders(final HeaderField methodField) throws Http2Exception {
    // RFC 9113 8.5: a classic CONNECT request carries :method and :authority
    // only and MUST omit :scheme and :path. classifying it here lets the
    // runner refuse an unsupported CONNECT with 501 instead of the malformed
    // request reset a missing :path would produce (and keeps a CONNECT that
    // does carry :path from being routed as an ordinary request)
    final String requestMethod = methodField == null ? null : methodField.getValue();
    if ("CONNECT".equals(requestMethod)) {
      if (pseudoHeaders.get(PSEUDO_SCHEME) != null || pseudoHeaders.get(PSEUDO_PATH) != null) {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "CONNECT must not carry :scheme or :path");
      }
      final HeaderField authority = pseudoHeaders.get(PSEUDO_AUTHORITY);
      if (authority == null || isEmpty(authority.getValue())) {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "missing required header field :authority");
      }
      return;
    }
    for (final var fieldName : requiredHeaderFields.values()) {
      final HeaderField ph = pseudoHeaders.get(fieldName);
      if (ph == null || isEmpty(ph.getValue())) {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "missing required header field " + fieldName);
      }
    }
  }

  private void validatePathOrigin(final HeaderField methodField) throws Http2Exception {
    // RFC 9113 8.3.1: an h2 request target is ALWAYS origin-form. an
    // absolute-form (":path: http://host/x") or scheme-relative path is a
    // malformed request, and the one this server routes on is not the one a
    // front entity that re-reads the authority would forward
    final HeaderField pathField = pseudoHeaders.get(PSEUDO_PATH);
    if (pathField == null) {
      return;
    }
    final String path = pathField.getValue();
    int start = 0;
    while (start < path.length() && (path.charAt(start) == ' ' || path.charAt(start) == '\t')) {
      start++;
    }
    final String method = methodField == null ? null : methodField.getValue();
    final boolean asteriskForm =
        start < path.length() && path.charAt(start) == '*' && start + 1 == path.length() && "OPTIONS".equals(method);
    if (!asteriskForm && (start == path.length() || path.charAt(start) != '/')) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, ":path must be in origin form");
    }
    if (path.indexOf('#') >= 0) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "fragment not allowed in :path");
    }
    // invalid percent escapes must not silently fall back to the raw
    // string and route differently from h1 (which rejects them as 400)
    for (int i = path.indexOf('%'); i >= 0; i = path.indexOf('%', i + 1)) {
      if (i + 2 >= path.length() || !isHex(path.charAt(i + 1)) || !isHex(path.charAt(i + 2))) {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "invalid percent-encoding in :path");
      }
    }
  }

  /** size. */
  public int size() {
    return fields.size();
  }

}
