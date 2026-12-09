package robaho.net.httpserver.api;

/** How the response body is framed after status/header normalization. */
public enum BodyMode {
  NO_BODY,
  FIXED_LENGTH,
  STREAMED,
  RAW_TUNNEL,
  INFORMATIONAL
}
