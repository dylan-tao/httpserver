package com.beeico.httpserver.http2.hpack;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import com.beeico.httpserver.http2.Http2ErrorCode;
import com.beeico.httpserver.http2.Http2Exception;
import com.beeico.httpserver.internal.BloomSet;
import com.beeico.httpserver.internal.OpenAddressMap;

/**
 * container for emitted Http2HeaderField from field block decoding. Many of the rules of valid
 * headers require multi-field inspection, so aggregating and validating at the end is an easier
 * design
 */
public class HeaderFieldList implements Iterable<Http2HeaderField> {

  private static final BloomSet prohibitedHeaderFields =
      BloomSet.of("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade");

  private static final BloomSet requiredHeaderFields = BloomSet.of(":path", ":method", ":scheme");

  private static final BloomSet pseudoHeadersIn = BloomSet.of(":authority", ":method", ":path", ":scheme");

  private final List<Http2HeaderField> fields = new ArrayList<>();

  private final OpenAddressMap pseudoHeaders = new OpenAddressMap(8);

  private boolean hasNonPseudoHeader = false;

  /** per-connection field pool: steady-state requests reuse these objects */
  private final List<Http2HeaderField> fieldPool = new ArrayList<>();

  private int poolIndex;

  /**
   * decoded-field size limit (our advertised SETTINGS_MAX_HEADER_LIST_SIZE):
   * name + value octets + 32 per field, counted AFTER decoding. 0 =
   * unlimited. the compressed-block byte cap alone does not bound this - a
   * field that compresses to a few bytes may decode to megabytes
   */
  private final int maxListBytes;

  /** running decoded size of the fields accepted so far */
  private int decodedBytes;

  public HeaderFieldList() {
    this(0);
  }

  /** @param maxListBytes the decoded size limit; 0 disables the check */
  public HeaderFieldList(int maxListBytes) {
    this.maxListBytes = maxListBytes;
  }

  /**
   * add a Http2HeaderField to the collection performing any per field validation
   */
  public void addHeaderField(Http2HeaderField source) throws Http2Exception {
    if (source.isPseudoHeader() && !pseudoHeadersIn.contains(source.getName())) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "invalid pseudo header " + source.getName());
    }
    if (prohibitedHeaderFields.contains(source.getName())) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "prohibited header field " + source.getName());
    }
    if (source.getName().equals("te") && !source.getValue().equals("trailers")) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "prohibited header field " + source.getName());
    }
    if (!source.isPseudoHeader()) {
      hasNonPseudoHeader = true;
    }
    if (source.isPseudoHeader() && hasNonPseudoHeader) {
      throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "pseudo-header fields must appear before regular header fields");
    }
    Http2HeaderField field = borrowField(source);
    if (maxListBytes > 0) {
      decodedBytes += HPackContext.utf8Length(field.getName())
          + (field.getValue() == null ? 0 : HPackContext.utf8Length(field.getValue())) + 32;
      if (decodedBytes > maxListBytes) {
        throw new Http2Exception(Http2ErrorCode.ENHANCE_YOUR_CALM, "decoded header list exceeds " + maxListBytes + " bytes");
      }
    }
    if (field.isPseudoHeader()) {
      if (pseudoHeaders.put(field.getName(), field) != null && requiredHeaderFields.contains(field.getName())) {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "invalid duplicate header " + field.getName());
      }
    }
    fields.add(field);
  }

  private Http2HeaderField borrowField(Http2HeaderField source) {
    Http2HeaderField field;
    if (poolIndex < fieldPool.size()) {
      field = fieldPool.get(poolIndex);
    } else {
      field = new Http2HeaderField();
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
  private static boolean isEmpty(String s) {
    if (s == null) {
      return true;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c != ' ' && c != '\t') {
        return false;
      }
    }
    return true;
  }

  public void addAll(List<Http2HeaderField> httpFields) throws Http2Exception {
    for (Http2HeaderField field : httpFields) {
      addHeaderField(field);
    }
  }

  /**
   * recycle this container for the next request on the same (reader)
   * thread: drops the field list and the pseudo-header map. the
   * per-connection scratch pattern mirrors h1's HEADER_TABLE - the
   * retained ArrayList capacity converges to this connection's request
   * header count, so steady-state requests stop allocating the list
   * (JFR: 22.9MB/30k through HeaderFieldList + the decode list copy)
   */
  public void reset() {
    fields.clear();
    pseudoHeaders.clear();
    hasNonPseudoHeader = false;
    poolIndex = 0;
    decodedBytes = 0;
  }

  @Override
  public Iterator<Http2HeaderField> iterator() {
    return fields.iterator();
  }

  /**
   * perform the multi-field validation of the collection of header fields
   */
  public void validate() throws Http2Exception {
    for (var fieldName : requiredHeaderFields.values()) {
      var ph = pseudoHeaders.get(fieldName);
      if (ph == null || isEmpty(((Http2HeaderField) ph).getValue())) {
        throw new Http2Exception(Http2ErrorCode.PROTOCOL_ERROR, "missing required header field " + fieldName);
      }
    }
  }

  public int size() {
    return fields.size();
  }

}
