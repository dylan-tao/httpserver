package com.beeico.bixi.http2.hpack;

import com.beeico.bixi.api.HeaderMap;
import com.beeico.bixi.api.internal.OpenAddressingTable;
import com.beeico.bixi.http2.Http2ErrorCode;
import com.beeico.bixi.http2.Http2Exception;
import com.beeico.bixi.http2.frame.FrameFlag;
import com.beeico.bixi.http2.frame.FrameFlag.FlagSet;
import com.beeico.bixi.http2.frame.FrameHeader;
import com.beeico.bixi.http2.frame.FrameType;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** HpackContext. */
public class HpackContext {

  /** PSEUDO_STATUS. */
  static final String PSEUDO_STATUS = ":status";

  /**
   * per-connection cache for decoded literal header names. decode runs on
   * the connection's single reader thread, so this is a plain HashMap:
   * no cross-connection CAS / CHM bookkeeping on the hot path (JFR: the
   * old global NAME_INTERN putIfAbsent + UPPER_CACHE normalize were two
   * contended global CHM lookups per header name). one miss per distinct
   * name caches BOTH the lowercase name and its normalized form, so a
   * hit skips interning AND normalize()/cachedCase() entirely. bounded:
   * novel names (scanners/fuzzers) cannot grow it past the cap.
   */
  private static final int DECODED_NAME_CAP = 64;

  /** newHashMap. */
  private final java.util.HashMap<String, DecodedName> decodedNames = java.util.HashMap.newHashMap(32);

  /**
   * per-connection cache for decoded literal header VALUES (and, via the
   * same helper, literal names). JFR flagged {@code String.<init>} as the
   * single largest CPU site: every literal value was reconstructed from its
   * bytes on every request even though the same small set of values (GET,
   * http, paths, hosts, content-type...) repeats endlessly. This cache is
   * keyed by the RAW wire bytes plus the huffman flag, so a hit skips BOTH
   * {@code new String} and {@code HuffmanCodec.decode}.
   * <p>Safety: keys are exact byte sequences (length + content + huffman bit)
   * compared with Arrays.equals on every probe - no hash-only match - so
   * arbitrary/colliding inputs still decode correctly. decode runs on the
   * connection's single reader thread, so a plain array needs no locking.
   * Fixed slots (direct-mapped, newest wins) bound memory for scanners.
   */
  private static final int DECODED_VALUE_SLOTS = 256;

  /**
   * largest literal value worth caching: an attacker can send a single
   * 64KB header value per slot, so uncapped slots pin up to 16MB per
   * connection even when the header never repeats. Names/values that
   * actually repeat are short; larger values simply skip the memo.
   */
  private static final int DECODED_VALUE_MAX_BYTES = 128;

  /** decodedValues. */
  private final DecodedValue[] decodedValues = new DecodedValue[DECODED_VALUE_SLOTS];

  /**
   * deque: addFirst (newest, lowest index) and evict-pollLast (oldest)
   * are both O(1), unlike an ArrayList where add(0,..) shifts the table
   */
  private final ArrayDeque<HeaderField> dynamicTable = new ArrayDeque<>(64);

  /** current dynamic table size in bytes (RFC 7541 section 4.1) */
  private int dynamicTableSize;

  /** hard upper bound from SETTINGS_HEADER_TABLE_SIZE (RFC 7541 4.2) */
  private final int tableSizeLimit;

  /** current limit, lowered by valid Dynamic Table Size Updates, never above tableSizeLimit */
  private int maxDynamicTableSize;

  /** one decode scratch field per connection; emitted fields are copied by the sink */
  private final HeaderField decodeScratch = new HeaderField();

  /** fieldListSinkTarget. */
  private HeaderFieldValidator fieldListSinkTarget;

  /** HeaderSink. */
  private final HeaderSink fieldListSink = new HeaderSink() {

    @Override
    public void add(final HeaderField field) throws Http2Exception {
      fieldListSinkTarget.addHeaderField(field);
    }

    @Override
    public boolean isEmpty() { return fieldListSinkTarget.size() == 0; }

  };

  /** listSinkTarget. */
  private List<HeaderField> listSinkTarget;

  /** HeaderSink. */
  private final HeaderSink listSink = new HeaderSink() {

    @Override
    public void add(final HeaderField field) {
      final HeaderField copy = new HeaderField();
      copy.setName(field.name, field.normalizedName);
      copy.setValue(field.value);
      listSinkTarget.add(copy);
    }

    @Override
    public boolean isEmpty() { return listSinkTarget.isEmpty(); }

  };

  /** of. */
  private static final FlagSet END_OF_HEADERS = FlagSet.of(FrameFlag.END_HEADERS);

  /** of. */
  private static final FlagSet END_OF_HEADERS_AND_STREAM = FlagSet.of(FrameFlag.END_HEADERS, FrameFlag.END_STREAM);

  private record DecodedName(String name, String normalizedName) {

  }

  private record DecodedValue(boolean huffman, byte[] raw, String value) {

    @Override
    public boolean equals(final Object o) {
      return o instanceof DecodedValue(boolean h, byte[] r, String v) && huffman == h && Arrays.equals(raw, r)
          && Objects.equals(value, v);
    }

    @Override
    public int hashCode() {
      return Objects.hash(huffman, Arrays.hashCode(raw), value);
    }

    @Override
    public String toString() {
      return "DecodedValue[huffman=" + huffman + ", raw=" + Arrays.toString(raw) + ", value=" + value + "]";
    }

  }

  /** decode a string literal from {@code buffer}, reusing a cached decode on a byte-exact hit. */
  private String decodeString(final byte[] buffer, final int index, final int length, final boolean huffman)
      throws Http2Exception {
    if (length <= DECODED_VALUE_MAX_BYTES) {
      final int slot = hashBytes(buffer, index, length, huffman) & (DECODED_VALUE_SLOTS - 1);
      final DecodedValue cached = decodedValues[slot];
      if (cached != null && cached.huffman == huffman && cached.raw.length == length
          && Arrays.equals(cached.raw, 0, cached.raw.length, buffer, index, index + length)) {
        return cached.value;
      }
      final String decoded = huffman ? HuffmanCodec.decode(buffer, index, length)
          : new String(buffer, index, length, java.nio.charset.StandardCharsets.UTF_8);
      decodedValues[slot] = new DecodedValue(huffman, Arrays.copyOfRange(buffer, index, index + length), decoded);
      return decoded;
    }
    return huffman ? HuffmanCodec.decode(buffer, index, length)
        : new String(buffer, index, length, java.nio.charset.StandardCharsets.UTF_8);
  }

  /** FNV-1a over the slice + huffman bit: cheap, no allocation, good spread for short values. */
  private static int hashBytes(final byte[] buffer, final int index, final int length, final boolean huffman) {
    int hash = huffman ? 0x9e3779b9 : 0x85ebca6b;
    for (int i = 0; i < length; i++) {
      hash = (hash ^ (buffer[index + i] & 0xFF)) * 16_777_619;
    }
    return hash;
  }

  /**
   * canonicalize a decoded literal header name: validate lowercase (RFC
   * 7540 8.1.2) and return its canonical + normalized forms from the
   * connection cache. validation is skipped on a hit because String.equals
   * on the key guarantees identical chars were validated on first sight.
   * the token-charset rule (RFC 9113 8.3.1) lives in HeaderFieldValidator.add,
   * where an illegal name becomes a stream-scoped violation instead of
   * aborting the block mid-decode and desyncing the dynamic table
   */
  private DecodedName decodeName(final String raw) throws Http2Exception {
    final DecodedName cached = decodedNames.get(raw);
    if (cached != null) {
      return cached;
    }
    for (int i = 0; i < raw.length(); i++) {
      final char c = raw.charAt(i);
      if (c >= 'A' && c <= 'Z') {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "header field name is not lowercase " + raw);
      }
    }
    final DecodedName result = new DecodedName(raw, HeaderField.normalize(raw));
    if (decodedNames.size() < DECODED_NAME_CAP) {
      decodedNames.put(raw, result);
    }
    return result;
  }

  /** HpackContext. */
  public HpackContext() {
    this(4096);
  }

  /** @param tableSizeLimit the SETTINGS_HEADER_TABLE_SIZE we advertise to the peer */
  public HpackContext(final int tableSizeLimit) {
    this.tableSizeLimit = Math.max(0, tableSizeLimit);
    this.maxDynamicTableSize = this.tableSizeLimit;
  }

  /** getHeaderField. */
  public HeaderField getHeaderField(final int index) {
    if (index > 0 && index <= 61) {
      return Rfc7541StaticTable.getHeaderField(index);
    } else {
      // walk the deque: index 62 is the most recently added entry
      int i = index - 62;
      for (final var field : dynamicTable) {
        if (i-- == 0) {
          return field;
        }
      }
      return null;
    }
  }

  /** addHeaderField. */
  public void addHeaderField(final HeaderField field) {
    // the decode scratch is reused: the dynamic table needs its own entry
    final HeaderField stored = new HeaderField();
    stored.setName(field.name, field.normalizedName);
    stored.setValue(field.value);
    dynamicTable.addFirst(stored);
    dynamicTableSize += fieldSize(stored);
    evict();
  }

  /**
   * the size of a field entry, in bytes, as defined by RFC 7541 section 4.1.
   * the byte count is the UTF-8 wire length, NOT String.length()'s UTF-16
   * code units: undercounting a multibyte entry evicted later than the
   * peer's own accounting and permanently desynced the dynamic table
   */
  private static int fieldSize(final HeaderField field) {
    return utf8Length(field.name) + (field.value == null ? 0 : utf8Length(field.value)) + 32;
  }

  /** UTF-8 byte length: length() for ASCII, a full encode only when multibyte */
  static int utf8Length(final String s) {
    for (int i = 0; i < s.length(); i++) {
      if (s.charAt(i) > 0x7F) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
      }
    }
    return s.length();
  }

  /** evict entries from the end of the table until it fits the configured maximum */
  private void evict() {
    while (dynamicTableSize > maxDynamicTableSize && !dynamicTable.isEmpty()) {
      final var removed = dynamicTable.pollLast();
      dynamicTableSize -= fieldSize(removed);
    }
  }

  /** HeaderSink. */
  private interface HeaderSink {

    /** add. */
    void add(HeaderField field) throws Http2Exception;

    /** isEmpty. */
    boolean isEmpty();

  }

  /** Decodes into a caller-owned list, cleared before use. */
  public void decodeInto(final byte[] buffer, final List<HeaderField> headers) throws Http2Exception {
    headers.clear();
    listSinkTarget = headers;
    try {
      decodeInto(buffer, listSink);
    } finally {
      listSinkTarget = null;
    }
  }

  /**
   * Decodes directly into a validated {@link HeaderFieldValidator}. The caller must
   * {@code reset()} it first; this avoids the raw-list-plus-copy shape.
   */
  public void decodeInto(final byte[] buffer, final HeaderFieldValidator headers) throws Http2Exception {
    fieldListSinkTarget = headers;
    try {
      decodeInto(buffer, fieldListSink);
    } finally {
      fieldListSinkTarget = null;
    }
  }

  private void decodeInto(final byte[] buffer, final HeaderSink sink) throws Http2Exception {
    int index = 0;

    try {

      while (index < buffer.length) {
        final HeaderField headerField = decodeScratch;
        if ((buffer[index] & 0x80) > 0) {
          index = decodeIndexedHeaderField(buffer, index, headerField);
        } else if ((buffer[index] & 0x40) > 0) {
          // Literal Header Field with Incremental Indexing
          index = decodeFieldWithIncrementalIndexing(buffer, index, headerField);
        } else if ((buffer[index] & 0xF0) == 0) {
          // Literal Header Field without Indexing
          index = decodeLiteralFieldWithoutIndexing(buffer, index, headerField);
        } else if ((buffer[index] & 0xF0) == 0x10) {
          // Literal Header Field never Indexed
          // never-indexed and without-indexing decode identically: the 4-bit
          // prefix distinction was consumed by decodeInto
          index = decodeLiteralFieldWithoutIndexing(buffer, index, headerField);
        } else if ((buffer[index] & 0xE0) == 0x20) {
          if (!sink.isEmpty()) {
            throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR,
                "Dynamic table size update must occur at beginning of block");
          }
          index = decodeDynamicTableSizeUpdate(buffer, index);
          continue;
        } else {
          throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR, "Invalid header field representation " + buffer[index]);
        }
        sink.add(headerField);
      }
    } catch (Http2Exception e) {
      throw e;
    } catch (Exception e) {
      throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR, e);
    }
  }

  private int decodeIndexedHeaderField(final byte[] buffer, int index, final HeaderField headerField) throws Http2Exception {
    final long packed = decodeUnsignedInteger(buffer, index, 7);
    final int headerIndex = packedValue(packed);
    index = packedIndex(packed);

    final HeaderField field = getHeaderField(headerIndex);
    if (field == null) {
      throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR,
          "Invalid header index " + headerIndex + ", dynamic: " + dynamicTable);
    }

    headerField.setName(field.name, field.normalizedName);
    headerField.setValue(field.value);

    return index;
  }

  private int decodeFieldWithIncrementalIndexing(final byte[] buffer, int index, final HeaderField headerField)
      throws Http2Exception {
    final long packed = decodeUnsignedInteger(buffer, index, 6);
    final int headerIndex = packedValue(packed);
    index = packedIndex(packed);

    index = decodeFieldName(buffer, index, headerIndex, headerField);
    index = decodeFieldValue(buffer, index, headerField);

    addHeaderField(headerField);

    return index;
  }

  private int decodeLiteralFieldWithoutIndexing(final byte[] buffer, int index, final HeaderField headerField)
      throws Http2Exception {
    final long packed = decodeUnsignedInteger(buffer, index, 4);
    final int headerIndex = packedValue(packed);
    index = packedIndex(packed);

    index = decodeFieldName(buffer, index, headerIndex, headerField);
    index = decodeFieldValue(buffer, index, headerField);
    return index;
  }

  private int decodeDynamicTableSizeUpdate(final byte[] buffer, int index) throws Http2Exception {
    final long packed = decodeUnsignedInteger(buffer, index, 5);
    final int size = packedValue(packed);
    index = packedIndex(packed);

    if (size > tableSizeLimit) {
      throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR, "Dynamic table size update too large: " + size);
    }

    maxDynamicTableSize = size;
    evict();

    return index;
  }

  private int decodeFieldName(final byte[] buffer, int index, final int headerIndex, final HeaderField headerField)
      throws Http2Exception {
    if (headerIndex == 0) {
      final boolean huffmanCode = (buffer[index] & 0x80) != 0;
      final long packed = decodeUnsignedInteger(buffer, index, 7);
      index = packedIndex(packed);
      final int length = packedValue(packed);
      if ((long) index + length > buffer.length) {
        throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR, "header field name length exceeds header block");
      }
      // byte-exact cached decode: skips new String / HuffmanCodec.decode on hits
      final String value = decodeString(buffer, index, length, huffmanCode);
      index += length;
      // one connection-local lookup, no global intern +
      // normalize CHM pair; validation lives in decodeName (miss only)
      final DecodedName decoded = decodeName(value);
      headerField.setName(decoded.name, decoded.normalizedName);
    } else {
      final var field = getHeaderField(headerIndex);
      if (field == null) {
        throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR, "Invalid header index " + headerIndex);
      }
      headerField.setName(field.name, field.normalizedName);
    }
    return index;
  }

  private int decodeFieldValue(final byte[] buffer, int index, final HeaderField headerField) throws Http2Exception {
    // Check if Huffman coding is used
    final boolean huffmanCode = (buffer[index] & 0x80) != 0;
    final long packed = decodeUnsignedInteger(buffer, index, 7);
    index = packedIndex(packed);
    final int length = packedValue(packed);
    // a length beyond the end of the block is rejected before any decode
    if ((long) index + length > buffer.length) {
      throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR, "header field value length exceeds header block");
    }

    // Cached decode returns byte-exact strings on hits and skips Huffman
    // decoding entirely; explicit UTF-8 is preserved (RFC 7540 8.1.2)
    final String value = decodeString(buffer, index, length, huffmanCode);
    headerField.setValue(value);

    return index + length;
  }

  /**
   * decode an HPACK varint, returning (value << 32) | nextIndex packed in a
   * long: a record per varint would allocate 1-3 objects per header
   * field (field index, name length, value length)
   */
  private static long decodeUnsignedInteger(final byte[] buffer, int index, final int prefixBits) throws Http2Exception {
    final int value = buffer[index] & ((1 << prefixBits) - 1);
    index++;
    if (value < ((1 << prefixBits) - 1)) {
      return ((long) value << 32) | index;
    }

    // accumulate in a long with an explicit bound: an unbounded int
    // accumulator wraps on >=6 continuation bytes (at m=28 the shift
    // sets the sign bit, at m>=35 the shift count silently wraps mod
    // 32). a wrapped NEGATIVE value would otherwise pass the dynamic-table
    // size-update check (> 4096) and silently wipe the table, permanently
    // desyncing the connection's HPACK state from the peer's. RFC 7541
    // 5.1: overlong or out-of-range integer encodings MUST be treated
    // as decoding errors
    long acc = value;
    int m = 0;
    int b;
    do {
      b = buffer[index] & 0xFF;
      acc += (b & 0x7FL) << m;
      // reject BOTH overflow directions AND overlong encodings: at
      // m=63 the long sign bit wraps acc negative (passes a plain
      // > MAX_VALUE check), and from m=70 the shift count wraps mod 64
      // landing bytes in wrong positions. a 31-bit value needs at most
      // 5 continuation bytes; more is either overlong or overflowing
      if (acc > Integer.MAX_VALUE || acc < 0 || m >= 35) {
        throw new Http2Exception(Http2ErrorCode.COMPRESSION_ERROR, "integer encoding overflows 31 bits or is overlong");
      }
      m += 7;
      index++;
    } while ((b & 0x80) != 0);

    return (acc << 32) | index;
  }

  private static int packedValue(final long packed) {
    return (int) (packed >>> 32);
  }

  private static int packedIndex(final long packed) {
    return (int) packed;
  }

  /**
   * encode a response header block into an exact-size HPACK fragment,
   * ready to be streamed as HEADERS (+CONTINUATION) frames split at the
   * PEER's advertised SETTINGS_MAX_FRAME_SIZE (RFC 7540 4.3/6.5.2:
   * outbound frames must obey the receiver's limit) - the caller passes
   * {@code connection.remoteMaxFrameSize()} to
   * {@link EncodedHeaderBlock#writeFrames}.
   * encoding runs OUTSIDE the connection lock: the caller takes the lock
   * only for the writes - the encoding (string building, HPACK) is
   * stream-local, and keeping it out of the critical section lets
   * concurrent streams on a connection scale with cores.
   * building the block in a ByteArrayOutputStream, copying it out with
   * toByteArray() and then copying each fragment into a fresh
   * byte[9+len] frame array would add a block copy plus a per-frame
   * allocation: this block is encoded positionally at its final size,
   * and each frame is written as the 9-byte header through the caller's
   * scratch plus a direct slice of this block - no block-level copy, no
   * per-frame array allocations
   * <p>Deferred (a bandwidth feature - NOT throughput): the encoder
   * emits every VALUE as a literal (static-table names indexed, huffman
   * chosen per RFC 7541 5.2 shorter-of); it never INDEXES into a dynamic
   * table, so repeated name-value pairs (server, content-type, cookies)
   * are re-encoded per response. adding an encoder-side dynamic table
   * with reverse indices (see "Exploring HTTP/2 Header Compression",
   * CFI'17, the nghttp2/h2o authors - https://www.mew.org/~kazu/doc/paper/hpack-2017.pdf)
   * would cut outbound header bytes roughly 2-3x (their measured
   * compression ratios: static+huffman ~0.66, +dynamic table ~0.31) but
   * measured rps on loopback benchmarks stays within noise - the wins
   * are egress bytes on WAN/traffic-billed deployments only. the cost:
   * HPACK state must advance in frame order, forcing encoding back
   * under the connection lock (serializing concurrent streams), plus
   * per-connection reverse indices, peer SETTINGS_HEADER_TABLE_SIZE
   * negotiation, and never-indexed handling for set-cookie. the decoder
   * side (dynamic table + huffman decode) is already complete.
   */
  public static EncodedHeaderBlock encodeHeaderBlock(final HeaderMap headers) throws IOException {
    return encodeHeaderBlock(headers, (EncodedHeaderBlock) null);
  }

  /**
   * like {@link #encodeHeaderBlock(HeaderMap, EncodedHeaderBlock)} but tries
   * every block in a connection-level pool before allocating fresh. avoids
   * the per-response EncodedHeaderBlock allocation when a muxed burst has
   * more concurrent encoders than a single scratch slot can serve.
   */
  public static EncodedHeaderBlock encodeHeaderBlock(final HeaderMap headers, final EncodedHeaderBlock[] pool)
      throws IOException {
    EncodedHeaderBlock fields = null;
    if (pool != null) {
      for (final EncodedHeaderBlock candidate : pool) {
        if (candidate.tryBorrow()) {
          fields = candidate;
          break;
        }
      }
    }
    if (fields == null) {
      fields = new EncodedHeaderBlock(Math.max(256, headers.size() * 64 + 64));
    }
    return encodeWith(fields, headers);
  }

  /**
   * encode the response headers into the given reusable block when it is
   * free (borrow CAS), otherwise into a fresh one. the CALLER must
   * release the block after writeFrames consumed it - the returned
   * flag tells whether the scratch was used. connection-level reuse:
   * the pooled block retains the peak capacity this connection encoded,
   * so steady-state responses (same shape) stop allocating entirely
   */
  public static EncodedHeaderBlock encodeHeaderBlock(final HeaderMap headers, final EncodedHeaderBlock scratch)
      throws IOException {
    // ':status' is required and the only allowed outbound pseudo header.
    // checked BEFORE borrowing the scratch: a throw after a
    // successful tryBorrow() never releases it, permanently locking the
    // connection's scratch - every later response on that connection
    // would allocate a fresh block for its remaining lifetime
    final String status = headers.getFirstNormalized(PSEUDO_STATUS);
    if (status == null) {
      throw new IOException("response is missing the required :status pseudo header");
    }
    // sized from the header count: a fixed 256 would start ~2 growth
    // copies behind for a typical response (average block ~800 bytes)
    final EncodedHeaderBlock fields =
        scratch != null && scratch.tryBorrow() ? scratch : new EncodedHeaderBlock(Math.max(256, headers.size() * 64 + 64));
    return encodeWith(fields, headers, status);
  }

  /**
   * encode into an already-claimed block (borrowed scratch or fresh). the
   * caller's release() sits in a finally that an encode-phase throw never
   * reaches, so release on ANY failure here - otherwise a failed encode
   * leaves the scratch permanently borrowed and every later response on
   * the connection allocates fresh
   */
  private static EncodedHeaderBlock encodeWith(final EncodedHeaderBlock fields, final HeaderMap headers) throws IOException {
    final String status = headers.getFirstNormalized(PSEUDO_STATUS);
    if (status == null) {
      fields.release();
      throw new IOException("response is missing the required :status pseudo header");
    }
    return encodeWith(fields, headers, status);
  }

  private static EncodedHeaderBlock encodeWith(final EncodedHeaderBlock fields, final HeaderMap headers, final String status)
      throws IOException {
    try {
      encodeInto(fields, status, headers);
    } catch (Throwable t) {
      fields.release();
      throw t;
    }
    return fields;
  }

  /** the append loop shared by the failure-safe wrapper (see above) */
  private static void encodeInto(final EncodedHeaderBlock fields, final String status, final HeaderMap headers)
      throws IOException {
    fields.reset();
    fields.appendField(PSEUDO_STATUS, status);

    // index loop: no BiConsumer capture on the per-response encoding path.
    // names are passed in their normalized form; appendField resolves the
    // lowercase wire form + static index from the block-local cache
    for (int slot = headers.nextEntry(0); slot >= 0; slot = headers.nextEntry(slot + 1)) {
      final String name = headers.keyAt(slot);
      if (name.charAt(0) == ':') {
        continue;
      }
      validateOutboundName(name);
      final Object v = headers.rawValueAt(slot);
      if (v instanceof String single) {
        validateOutboundValue(name, single);
        fields.appendField(name, single);
      } else if (v instanceof List<?> values) {
        for (final Object item : values) {
          final String value = (String) item;
          validateOutboundValue(name, value);
          fields.appendField(name, value);
        }
      }
    }
  }

  private static void validateOutboundName(final String name) throws IOException {
    if (name == null || name.isEmpty()) {
      throw new IOException("empty response header name");
    }
    for (int i = 0; i < name.length(); i++) {
      final char c = name.charAt(i);
      final boolean ok =
          (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
      if (!ok) {
        throw new IOException("illegal h2 response header name: " + name);
      }
    }
  }

  private static void validateOutboundValue(final String name, final String value) throws IOException {
    if (value == null) {
      throw new IOException("illegal h2 response header value for " + name);
    }
    for (int i = 0; i < value.length(); i++) {
      final char c = value.charAt(i);
      if (c == 0x7f || (c < 0x20 && c != '\t')) {
        throw new IOException("illegal h2 response header value for " + name);
      }
    }
  }

  /**
   * an encoded HPACK response block with direct frame streaming. grown
   * geometrically while encoding (a typical response fits the initial
   * size); {@link #writeFrames} emits HEADERS/CONTINUATION frames as the
   * 9-byte frame header through the caller's scratch plus direct block
   * slices, so there is no block-level toByteArray() copy and no
   * per-frame byte[9+len] allocation + arraycopy
   */
  public static final class EncodedHeaderBlock {

    /** buf. */
    private byte[] buf;

    /** len. */
    private int len;

    /**
     * FREE/BORROWED latch for connection-level reuse: encoding runs
     * OUTSIDE the connection lock (concurrent streams race), so
     * borrowing is a CAS - a busy block means the caller allocates its
     * own and the pooled one returns after the next write. the reuse
     * needs no serialization of concurrent encoders
     */
    private final java.util.concurrent.atomic.AtomicBoolean borrowed = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * released blocks above this capacity shrink back to the initial size:
     * typical response heads are under 8KB; anything above is an outlier
     * whose capacity must not be retained
     */
    private static final int RETAIN_CAPACITY_LIMIT = 64 * 1024;

    /**
     * scratch for stringEncodedSize to hand its huffman length to
     * encodeStringInto: an instance field (not a fresh int[1] per field)
     * because appendField runs per response header under the connection
     * lock on the single writer thread
     */
    private final int[] huffLenScratch = new int[1];

    /** reusable scratch for ASCII header value bytes (see HeaderField.asciiInto) */
    private final byte[] valueScratch = new byte[512];

    /** separate scratch for the name so the literal-field path keeps both live at once */
    private final byte[] nameScratch = new byte[128];

    /**
     * per-block encode-name cache: a borrowed block is owned by exactly
     * one encoder, so this needs no locking. caches (normalized name ->
     * lowercase wire name + static-table index), replacing two global
     * lookups per response header (lowercase CHM + getIndex map).
     * bounded so attacker-controlled response names cannot grow it.
     */
    private static final int ENCODE_NAME_CAP = 64;

    /** newHashMap. */
    private final java.util.HashMap<String, EncodedName> encodeNames = java.util.HashMap.newHashMap(32);

    /**
     * per-block encode-value cache: the fully encoded HPACK string literal
     * (length prefix + huffman/raw payload) depends only on the value String,
     * not on how the name was encoded. JFR flagged HuffmanCodec.encodeInto as a
     * top site - response values (content-type, repeated ids, PreRenderedResponse
     * bodies' headers) recur across requests, so caching the literal bytes
     * skips stringEncodedSize + HuffmanCodec.encodedLength + encodeInto on hits.
     * block-local (single owner) and bounded; ASCII fast path still used on
     * a miss.
     */
    private static final int ENCODE_VALUE_CAP = 64;

    /** newHashMap. */
    private final java.util.HashMap<String, byte[]> encodeValues = java.util.HashMap.newHashMap(32);

    /** FIFO ring of keys in encodeValues; once full, new values evict the oldest */
    private final String[] encodeValueRing = new String[ENCODE_VALUE_CAP];

    /** encodeValueRingPos. */
    private int encodeValueRingPos;

    /** EncodedHeaderBlock. */
    public EncodedHeaderBlock(final int capacity) {
      buf = new byte[capacity];
    }

    /** try to claim this block for reuse; false when already in flight */
    public boolean tryBorrow() {
      return borrowed.compareAndSet(false, true);
    }

    /** release after writeFrames consumed the block; same thread that borrowed */
    public void release() {
      reset();
      if (buf.length > RETAIN_CAPACITY_LIMIT) {
        // a 1MB response head must not pin 1MB per idle connection for the
        // connection's remaining lifetime - 200 such connections are 200MB.
        // one oversized response pays one re-grow;
        // steady-state shapes (a few KB) stay under the limit untouched
        buf = new byte[512];
      }
      borrowed.set(false);
    }

    /**
     * drop the length, keep the capacity: called by encodeHeaderBlock on
     * a freshly borrowed (or fresh) block before appending, and by
     * release() after consumption
     */
    void reset() {
      len = 0;
    }

    private void ensure(final int extra) {
      if (len + extra > buf.length) {
        buf = java.util.Arrays.copyOf(buf, Math.max(buf.length * 2, len + extra));
      }
    }

    private void append(final byte[] encoded) {
      ensure(encoded.length);
      System.arraycopy(encoded, 0, buf, len, encoded.length);
      len += encoded.length;
    }

    private record EncodedName(String lower, Integer index) {

    }

    private EncodedName resolveEncodeName(final String name) {
      final EncodedName cached = encodeNames.get(name);
      if (cached != null) {
        return cached;
      }
      final String lower = HeaderField.lowercase(name);
      final EncodedName resolved = new EncodedName(lower, Rfc7541StaticTable.getIndex(lower));
      if (encodeNames.size() < ENCODE_NAME_CAP) {
        encodeNames.put(name, resolved);
      }
      return resolved;
    }

    private byte[] encodedValue(final String value) {
      final byte[] cached = encodeValues.get(value);
      if (cached != null) {
        return cached;
      }
      final int vlen = HeaderField.asciiInto(value, valueScratch);
      final byte[] bytes;
      final int byteLen;
      if (vlen >= 0) {
        bytes = valueScratch;
        byteLen = vlen;
      } else {
        bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byteLen = bytes.length;
      }
      final int size = stringEncodedSize(bytes, byteLen, huffLenScratch);
      final byte[] encoded = new byte[size];
      encodeStringInto(encoded, 0, bytes, byteLen, huffLenScratch[0]);
      if (encodeValues.size() >= ENCODE_VALUE_CAP) {
        final String evicted = encodeValueRing[encodeValueRingPos];
        if (evicted != null) {
          encodeValues.remove(evicted);
        }
      }
      encodeValues.put(value, encoded);
      encodeValueRing[encodeValueRingPos] = value;
      encodeValueRingPos = (encodeValueRingPos + 1) % ENCODE_VALUE_CAP;
      return encoded;
    }

    /**
     * append one encoded header field, written positionally. the value's
     * complete string literal (length prefix + payload) is produced once by
     * {@link #encodedValue} and reused for repeated values, skipping the
     * Huffman sizing/encoding on hits (the response-side JFR hot path).
     */
    void appendField(final String name, final String value) {
      if (PSEUDO_STATUS.equals(name)) {
        final byte[] result = Rfc7541StaticTable.STATUSES.get(value);
        if (result != null) {
          append(result);
          return;
        }
      }
      // one block-local lookup, not a global lowercase CHM plus the
      // static-table getIndex map; both are hit on every response header
      final EncodedName enc = resolveEncodeName(name);
      final Integer index = enc.index;
      final String lower = enc.lower;
      final byte[] valueLiteral = encodedValue(value);

      if (index != null) {
        final int prefixSize = indexedFieldEncodedSize(index, 4);
        ensure(prefixSize + valueLiteral.length);
        final int pos = encodeIndexedFieldInto(buf, len, index, 4);
        System.arraycopy(valueLiteral, 0, buf, pos, valueLiteral.length);
        len = pos + valueLiteral.length;
      } else {
        int nameLen = HeaderField.asciiInto(lower, nameScratch);
        final byte[] nameBytes;
        if (nameLen >= 0) {
          nameBytes = nameScratch;
        } else {
          nameBytes = lower.getBytes(java.nio.charset.StandardCharsets.UTF_8);
          nameLen = nameBytes.length;
        }
        final int nameSize = stringEncodedSize(nameBytes, nameLen, huffLenScratch);
        final int nameHuffLen = huffLenScratch[0];
        ensure(1 + nameSize + valueLiteral.length);
        buf[len] = 0x00; // Literal Header Field without Indexing
        final int pos = encodeStringInto(buf, len + 1, nameBytes, nameLen, nameHuffLen);
        System.arraycopy(valueLiteral, 0, buf, pos, valueLiteral.length);
        len = pos + valueLiteral.length;
      }
    }

    /**
     * stream this block as complete HEADERS/CONTINUATION frames into
     * the connection output stream: per frame the 9-byte header goes
     * through the caller's scratch and the fragment is a direct slice.
     * the frame-split and flag logic is byte-identical to the old
     * encodeHeaderBlockFrames. returns the frame count for the caller.
     * MUST run under the connection lock
     */
    public int writeFrames(final java.io.OutputStream os, final byte[] frameHeaderScratch, final int streamId,
        final boolean endStream, final int maxFrameSize) throws IOException {
      int off = 0;
      int frames = 0;
      while (true) {
        final int fragLen = Math.min(len - off, maxFrameSize);
        final boolean last = off + fragLen == len;
        final FlagSet flags = fragmentFlags(off, last, endStream);
        FrameHeader.encodeInto(frameHeaderScratch, fragLen, off == 0 ? FrameType.HEADERS : FrameType.CONTINUATION, flags,
            streamId);
        os.write(frameHeaderScratch, 0, FrameHeader.LENGTH);
        os.write(buf, off, fragLen);
        frames++;
        off += fragLen;
        if (last) {
          return frames;
        }
      }
    }

    private static FlagSet fragmentFlags(final int off, final boolean last, final boolean endStream) {
      if (off != 0) {
        return last ? END_OF_HEADERS : FrameFlag.NONE;
      }
      if (last) {
        return endStream ? END_OF_HEADERS_AND_STREAM : END_OF_HEADERS;
      }
      return endStream ? FlagSet.of(FrameFlag.END_STREAM) : FrameFlag.NONE;
    }

    /*
     * exact encoded size of a string literal: huffman when shorter (RFC 7541
     * 5.2 "SHOULD"), literal otherwise - varint length prefix + payload.
     * also returns the huffman length via the encodedLengths out-param so
     * the caller can pass it to encodeStringInto, which must make the SAME
     * huffman-vs-literal decision without re-walking the code table (the
     * old shape computed HuffmanCodec.encodedLength twice per field)
     */
    /** exact encoded size of the first {@code len} bytes of a scratch buffer */
    private static int stringEncodedSize(final byte[] value, final int len, final int[] encodedLengths) {
      final int huffLen = HuffmanCodec.encodedLength(value, len);
      encodedLengths[0] = huffLen;
      if (huffLen < len) {
        return stringLengthPrefixSize(huffLen) + huffLen;
      }
      return stringLengthPrefixSize(len) + len;
    }

    /** size of the 7-bit prefix varint length prefix for a payload of len bytes */
    private static int stringLengthPrefixSize(final int len) {
      if (len < 127) {
        return 1;
      }
      int remainder = len - 127;
      int varintBytes = 1;
      while (remainder >= 128) {
        varintBytes++;
        remainder >>>= 7;
      }
      return 1 + varintBytes;
    }

    /*
     * write a string literal into the target buffer at pos: huffman-coded
     * when shorter (flag bit set), raw otherwise. the huffLen argument is
     * the length the sizing pass (stringEncodedSize) already computed -
     * the two MUST agree, so it is passed instead of recomputed. returns
     * the new position
     */
    /** write the first {@code len} bytes of a scratch buffer as a string literal */
    private static int encodeStringInto(final byte[] out, int pos, final byte[] value, final int len, final int huffLen) {
      if (huffLen < len) {
        pos = encodeLengthPrefix(out, pos, huffLen, true);
        return HuffmanCodec.encodeInto(value, len, out, pos);
      }
      pos = encodeLengthPrefix(out, pos, len, false);
      System.arraycopy(value, 0, out, pos, len);
      return pos + len;
    }

    /**
     * write the 7-bit prefix varint string length (huffman flag bit per the
     * argument) into the target buffer at pos
     */
    private static int encodeLengthPrefix(final byte[] out, int pos, final int len, final boolean huffman) {
      final int flag = huffman ? 0x80 : 0x00;
      if (len < 127) {
        out[pos++] = (byte) (flag | len);
      } else {
        out[pos++] = (byte) (flag | 127);
        int remainder = len - 127;
        while (remainder >= 128) {
          out[pos++] = (byte) ((remainder & 0x7F) | 0x80);
          remainder >>>= 7;
        }
        out[pos++] = (byte) remainder;
      }
      return pos;
    }

    /** exact encoded size of an indexed field with the given prefix bits */
    private static int indexedFieldEncodedSize(int index, final int prefixBits) {
      final int mask = (1 << prefixBits) - 1;
      if (index < mask) {
        return 1;
      }
      index -= mask;
      int size = 2;
      while (index >= 128) {
        size++;
        index >>>= 7;
      }
      return size;
    }

    /**
     * write an indexed field (prefix bits + varint index) into the target
     * buffer at pos, returning the new position
     */
    private static int encodeIndexedFieldInto(final byte[] out, int pos, int index, final int prefixBits) {
      final int mask = (1 << prefixBits) - 1;
      if (index < mask) {
        out[pos++] = (byte) index;
        return pos;
      }
      out[pos++] = (byte) mask;
      index -= mask;
      while (index >= 128) {
        out[pos++] = (byte) ((index & 0x7F) | 0x80);
        index >>>= 7;
      }
      out[pos++] = (byte) index;
      return pos;
    }

  }

}

/** Rfc7541StaticTable. */
final class Rfc7541StaticTable {

  /** STATIC_HEADER_TABLE. */
  private static final HeaderField[] STATIC_HEADER_TABLE = new HeaderField[62];

  /** of. */
  static final Map<String, byte[]> STATUSES = Map.of("200", indexedField(8), "204", indexedField(9), "206", indexedField(10),
      "304", indexedField(11), "400", indexedField(12), "404", indexedField(13), "500", indexedField(14));

  /** String. */
  private static final OpenAddressingTable<String, Integer> STATIC_HEADER_NAME_TO_INDEX = new OpenAddressingTable<>(256);

  private Rfc7541StaticTable() { /* static table only */ }

  private static byte[] indexedField(final int index) {
    final byte[] buffer = new byte[1];
    buffer[0] = (byte) (0x80 | index);
    return buffer;
  }

  static {
    STATIC_HEADER_TABLE[1] = new HeaderField(":authority", null);
    STATIC_HEADER_TABLE[2] = new HeaderField(":method", "GET");
    STATIC_HEADER_TABLE[3] = new HeaderField(":method", "POST");
    STATIC_HEADER_TABLE[4] = new HeaderField(":path", "/");
    STATIC_HEADER_TABLE[5] = new HeaderField(":path", "/index.html");
    STATIC_HEADER_TABLE[6] = new HeaderField(":scheme", "http");
    STATIC_HEADER_TABLE[7] = new HeaderField(":scheme", "https");
    STATIC_HEADER_TABLE[8] = new HeaderField(HpackContext.PSEUDO_STATUS, "200");
    STATIC_HEADER_TABLE[9] = new HeaderField(HpackContext.PSEUDO_STATUS, "204");
    STATIC_HEADER_TABLE[10] = new HeaderField(HpackContext.PSEUDO_STATUS, "206");
    STATIC_HEADER_TABLE[11] = new HeaderField(HpackContext.PSEUDO_STATUS, "304");
    STATIC_HEADER_TABLE[12] = new HeaderField(HpackContext.PSEUDO_STATUS, "400");
    STATIC_HEADER_TABLE[13] = new HeaderField(HpackContext.PSEUDO_STATUS, "404");
    STATIC_HEADER_TABLE[14] = new HeaderField(HpackContext.PSEUDO_STATUS, "500");
    STATIC_HEADER_TABLE[15] = new HeaderField("accept-charset", null);
    STATIC_HEADER_TABLE[16] = new HeaderField("accept-encoding", "gzip, deflate");
    STATIC_HEADER_TABLE[17] = new HeaderField("accept-language", null);
    STATIC_HEADER_TABLE[18] = new HeaderField("accept-ranges", null);
    STATIC_HEADER_TABLE[19] = new HeaderField("accept", null);
    STATIC_HEADER_TABLE[20] = new HeaderField("access-control-allow-origin", null);
    STATIC_HEADER_TABLE[21] = new HeaderField("age", null);
    STATIC_HEADER_TABLE[22] = new HeaderField("allow", null);
    STATIC_HEADER_TABLE[23] = new HeaderField("authorization", null);
    STATIC_HEADER_TABLE[24] = new HeaderField("cache-control", null);
    STATIC_HEADER_TABLE[25] = new HeaderField("content-disposition", null);
    STATIC_HEADER_TABLE[26] = new HeaderField("content-encoding", null);
    STATIC_HEADER_TABLE[27] = new HeaderField("content-language", null);
    STATIC_HEADER_TABLE[28] = new HeaderField("content-length", null);
    STATIC_HEADER_TABLE[29] = new HeaderField("content-location", null);
    STATIC_HEADER_TABLE[30] = new HeaderField("content-range", null);
    STATIC_HEADER_TABLE[31] = new HeaderField("content-type", null);
    STATIC_HEADER_TABLE[32] = new HeaderField("cookie", null);
    STATIC_HEADER_TABLE[33] = new HeaderField("date", null);
    STATIC_HEADER_TABLE[34] = new HeaderField("etag", null);
    STATIC_HEADER_TABLE[35] = new HeaderField("expect", null);
    STATIC_HEADER_TABLE[36] = new HeaderField("expires", null);
    STATIC_HEADER_TABLE[37] = new HeaderField("from", null);
    STATIC_HEADER_TABLE[38] = new HeaderField("host", null);
    STATIC_HEADER_TABLE[39] = new HeaderField("if-match", null);
    STATIC_HEADER_TABLE[40] = new HeaderField("if-modified-since", null);
    STATIC_HEADER_TABLE[41] = new HeaderField("if-none-match", null);
    STATIC_HEADER_TABLE[42] = new HeaderField("if-range", null);
    STATIC_HEADER_TABLE[43] = new HeaderField("if-unmodified-since", null);
    STATIC_HEADER_TABLE[44] = new HeaderField("last-modified", null);
    STATIC_HEADER_TABLE[45] = new HeaderField("link", null);
    STATIC_HEADER_TABLE[46] = new HeaderField("location", null);
    STATIC_HEADER_TABLE[47] = new HeaderField("max-forwards", null);
    STATIC_HEADER_TABLE[48] = new HeaderField("proxy-authenticate", null);
    STATIC_HEADER_TABLE[49] = new HeaderField("proxy-authorization", null);
    STATIC_HEADER_TABLE[50] = new HeaderField("range", null);
    STATIC_HEADER_TABLE[51] = new HeaderField("referer", null);
    STATIC_HEADER_TABLE[52] = new HeaderField("refresh", null);
    STATIC_HEADER_TABLE[53] = new HeaderField("retry-after", null);
    STATIC_HEADER_TABLE[54] = new HeaderField("server", null);
    STATIC_HEADER_TABLE[55] = new HeaderField("set-cookie", null);
    STATIC_HEADER_TABLE[56] = new HeaderField("strict-transport-security", null);
    STATIC_HEADER_TABLE[57] = new HeaderField("transfer-encoding", null);
    STATIC_HEADER_TABLE[58] = new HeaderField("user-agent", null);
    STATIC_HEADER_TABLE[59] = new HeaderField("vary", null);
    STATIC_HEADER_TABLE[60] = new HeaderField("via", null);
    STATIC_HEADER_TABLE[61] = new HeaderField("www-authenticate", null);
  }
  static {
    // index by loop position: indexOf() inside the stream made this O(n^2)
    for (int i = 1; i < STATIC_HEADER_TABLE.length; i++) {
      final var field = STATIC_HEADER_TABLE[i];
      if (field != null) {
        STATIC_HEADER_NAME_TO_INDEX.put(field.name, i);
      }
    }
  }

  /** getIndex. */
  public static Integer getIndex(final String name) {
    return STATIC_HEADER_NAME_TO_INDEX.get(name);
  }

  /** getHeaderField. */
  public static HeaderField getHeaderField(final int index) {
    if (index < 1 || index >= STATIC_HEADER_TABLE.length) {
      return null;
    }
    return STATIC_HEADER_TABLE[index];
  }

}
