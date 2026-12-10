package com.beeico.httpserver.api;

/**
 * Preferred name for request/response middleware. {@link Filter} remains the
 * concrete base type so existing handlers keep compiling; new middleware can
 * extend either type.
 */
public abstract class Middleware extends Filter {}
