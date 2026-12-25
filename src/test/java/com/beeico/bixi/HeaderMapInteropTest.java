package com.beeico.bixi;

import com.beeico.bixi.api.HeaderMap;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * HeaderMap stays a dedicated header type (not a java.util.Map): toMap() is
 * the explicit interop snapshot, normalized, wire-ordered and isolated.
 */
public class HeaderMapInteropTest {

  @Test
  public void headerMapIsNotAJavaUtilMap() {
    Assertions.assertFalse(Map.class.isAssignableFrom(HeaderMap.class),
        "HeaderMap must stay a dedicated type; Map semantics do not fit normalized multi-value headers");
  }

  @Test
  public void toMapUsesNormalizedKeysAndWireOrder() {
    HeaderMap headers = new HeaderMap();
    headers.add("x-test", "a");
    headers.add("X-TEST", "b");
    headers.set("content-type", "text/plain");

    Map<String, List<String>> map = headers.toMap();
    Assertions.assertEquals(map.get("X-test"), List.of("a", "b"));
    Assertions.assertEquals(map.get("Content-type"), List.of("text/plain"));
    Assertions.assertEquals(map.size(), 2);
  }

  @Test
  public void toMapIsIsolatedFromLaterMutations() {
    HeaderMap headers = new HeaderMap();
    headers.add("X-One", "1");
    Map<String, List<String>> map = headers.toMap();

    headers.set("X-One", "changed");
    Assertions.assertEquals(map.get("X-one"), List.of("1"), "snapshot must not follow later writes");

    Assertions.assertThrows(UnsupportedOperationException.class, () -> map.get("X-one").add("2"));
    map.put("X-two", List.of("2"));
    Assertions.assertFalse(headers.containsNormalized("X-two"), "mutating the snapshot must not touch the source");
  }

  @Test
  public void toMapRoundTripsThroughMapConstructor() {
    HeaderMap headers = new HeaderMap();
    headers.add("X-Multi", "1");
    headers.add("X-Multi", "2");
    headers.set("X-Single", "only");

    HeaderMap copy = new HeaderMap(headers.toMap());
    Assertions.assertEquals(copy.get("X-multi"), List.of("1", "2"));
    Assertions.assertEquals(copy.getFirst("X-single"), "only");
    Assertions.assertEquals(copy.size(), 2);
  }

}
