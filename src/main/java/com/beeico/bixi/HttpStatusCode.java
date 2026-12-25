/*
 * Copyright (c) 2005, 2006, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package com.beeico.bixi;

import java.util.Map;

/** HttpStatusCode. */
public final class HttpStatusCode {

  /** HTTP_CONTINUE. */
  public static final int HTTP_CONTINUE = 100;

  /** HTTP_SWITCHING_PROTOCOLS. */
  public static final int HTTP_SWITCHING_PROTOCOLS = 101;

  /** HTTP_OK. */
  public static final int HTTP_OK = 200;

  /** HTTP_CREATED. */
  public static final int HTTP_CREATED = 201;

  /** HTTP_ACCEPTED. */
  public static final int HTTP_ACCEPTED = 202;

  /** HTTP_NOT_AUTHORITATIVE. */
  public static final int HTTP_NOT_AUTHORITATIVE = 203;

  /** HTTP_NO_CONTENT. */
  public static final int HTTP_NO_CONTENT = 204;

  /** HTTP_RESET. */
  public static final int HTTP_RESET = 205;

  /** HTTP_PARTIAL. */
  public static final int HTTP_PARTIAL = 206;

  /** HTTP_MULT_CHOICE. */
  public static final int HTTP_MULT_CHOICE = 300;

  /** HTTP_MOVED_PERM. */
  public static final int HTTP_MOVED_PERM = 301;

  /** HTTP_MOVED_TEMP. */
  public static final int HTTP_MOVED_TEMP = 302;

  /** HTTP_SEE_OTHER. */
  public static final int HTTP_SEE_OTHER = 303;

  /** HTTP_NOT_MODIFIED. */
  public static final int HTTP_NOT_MODIFIED = 304;

  /** HTTP_USE_PROXY. */
  public static final int HTTP_USE_PROXY = 305;

  /** HTTP_BAD_REQUEST. */
  public static final int HTTP_BAD_REQUEST = 400;

  /** HTTP_UNAUTHORIZED. */
  public static final int HTTP_UNAUTHORIZED = 401;

  /** HTTP_PAYMENT_REQUIRED. */
  public static final int HTTP_PAYMENT_REQUIRED = 402;

  /** HTTP_FORBIDDEN. */
  public static final int HTTP_FORBIDDEN = 403;

  /** HTTP_NOT_FOUND. */
  public static final int HTTP_NOT_FOUND = 404;

  /** HTTP_BAD_METHOD. */
  public static final int HTTP_BAD_METHOD = 405;

  /** HTTP_NOT_ACCEPTABLE. */
  public static final int HTTP_NOT_ACCEPTABLE = 406;

  /** HTTP_PROXY_AUTH. */
  public static final int HTTP_PROXY_AUTH = 407;

  /** HTTP_CLIENT_TIMEOUT. */
  public static final int HTTP_CLIENT_TIMEOUT = 408;

  /** HTTP_CONFLICT. */
  public static final int HTTP_CONFLICT = 409;

  /** HTTP_GONE. */
  public static final int HTTP_GONE = 410;

  /** HTTP_LENGTH_REQUIRED. */
  public static final int HTTP_LENGTH_REQUIRED = 411;

  /** HTTP_PRECON_FAILED. */
  public static final int HTTP_PRECON_FAILED = 412;

  /** HTTP_ENTITY_TOO_LARGE. */
  public static final int HTTP_ENTITY_TOO_LARGE = 413;

  /** HTTP_REQ_TOO_LONG. */
  public static final int HTTP_REQ_TOO_LONG = 414;

  /** HTTP_UNSUPPORTED_TYPE. */
  public static final int HTTP_UNSUPPORTED_TYPE = 415;

  /** RFC 6585 4: request header fields are too large */
  public static final int HTTP_REQ_HEADER_FIELDS_TOO_LARGE = 431;

  /** HTTP_INTERNAL_ERROR. */
  public static final int HTTP_INTERNAL_ERROR = 500;

  /** HTTP_NOT_IMPLEMENTED. */
  public static final int HTTP_NOT_IMPLEMENTED = 501;

  /** HTTP_BAD_GATEWAY. */
  public static final int HTTP_BAD_GATEWAY = 502;

  /** HTTP_UNAVAILABLE. */
  public static final int HTTP_UNAVAILABLE = 503;

  /** HTTP_GATEWAY_TIMEOUT. */
  public static final int HTTP_GATEWAY_TIMEOUT = 504;

  /** HTTP_VERSION. */
  public static final int HTTP_VERSION = 505;

  /** REASON_PHRASES. */
  private static final Map<Integer,
      String> REASON_PHRASES = Map.ofEntries(Map.entry(HTTP_OK, " OK"), Map.entry(HTTP_CONTINUE, " Continue"),
          Map.entry(HTTP_SWITCHING_PROTOCOLS, " Switching Protocols"), Map.entry(HTTP_CREATED, " Created"),
          Map.entry(HTTP_ACCEPTED, " Accepted"), Map.entry(HTTP_NOT_AUTHORITATIVE, " Non-Authoritative Information"),
          Map.entry(HTTP_NO_CONTENT, " No Content"), Map.entry(HTTP_RESET, " Reset Content"),
          Map.entry(HTTP_PARTIAL, " Partial Content"), Map.entry(HTTP_MULT_CHOICE, " Multiple Choices"),
          Map.entry(HTTP_MOVED_PERM, " Moved Permanently"), Map.entry(HTTP_MOVED_TEMP, " Temporary Redirect"),
          Map.entry(HTTP_SEE_OTHER, " See Other"), Map.entry(HTTP_NOT_MODIFIED, " Not Modified"),
          Map.entry(HTTP_USE_PROXY, " Use Proxy"), Map.entry(HTTP_BAD_REQUEST, " Bad Request"),
          Map.entry(HTTP_UNAUTHORIZED, " Unauthorized"), Map.entry(HTTP_PAYMENT_REQUIRED, " Payment Required"),
          Map.entry(HTTP_FORBIDDEN, " Forbidden"), Map.entry(HTTP_NOT_FOUND, " Not Found"),
          Map.entry(HTTP_BAD_METHOD, " Method Not Allowed"), Map.entry(HTTP_NOT_ACCEPTABLE, " Not Acceptable"),
          Map.entry(HTTP_PROXY_AUTH, " Proxy Authentication Required"), Map.entry(HTTP_CLIENT_TIMEOUT, " Request Time-Out"),
          Map.entry(HTTP_CONFLICT, " Conflict"), Map.entry(HTTP_GONE, " Gone"),
          Map.entry(HTTP_LENGTH_REQUIRED, " Length Required"), Map.entry(HTTP_PRECON_FAILED, " Precondition Failed"),
          Map.entry(HTTP_ENTITY_TOO_LARGE, " Request Entity Too Large"), Map.entry(HTTP_REQ_TOO_LONG, " Request-URI Too Large"),
          Map.entry(HTTP_UNSUPPORTED_TYPE, " Unsupported Media Type"),
          Map.entry(HTTP_REQ_HEADER_FIELDS_TOO_LARGE, " Request Header Fields Too Large"),
          Map.entry(HTTP_INTERNAL_ERROR, " Internal Server Error"), Map.entry(HTTP_NOT_IMPLEMENTED, " Not Implemented"),
          Map.entry(HTTP_BAD_GATEWAY, " Bad Gateway"), Map.entry(HTTP_UNAVAILABLE, " Service Unavailable"),
          Map.entry(HTTP_GATEWAY_TIMEOUT, " Gateway Timeout"), Map.entry(HTTP_VERSION, " HTTP Version Not Supported"));

  private HttpStatusCode() {}

  static String msg(final int code) {
    return REASON_PHRASES.getOrDefault(code, " ");
  }

}
