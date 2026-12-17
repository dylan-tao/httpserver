package com.beeico.httpserver;

import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;
import java.util.logging.Logger;
import com.beeico.httpserver.api.Filter;
import com.beeico.httpserver.api.HttpContext;
import com.beeico.httpserver.api.HttpExchange;

public class LoggingFilter extends Filter {

  private final Logger logger;

  private final DateFormat df;

  public LoggingFilter(Logger logger) throws IOException {
    df = DateFormat.getDateTimeInstance();
    this.logger = logger;
  }

  /**
   * The filter's implementation, which is invoked by the server
   */
  public void doFilter(HttpExchange t, Filter.Chain chain) throws IOException {
    chain.doFilter(t);
    String s = df.format(new Date());
    s = s + " " + t.getRequestMethod() + " " + t.target().rawTarget() + " ";
    s = s + " " + t.getResponseCode() + " " + t.getRemoteAddress();
    logger.info(s);
  }

  public void init(HttpContext ctx) {}

  public String description() {
    return "Request logger";
  }

  public void destroy(HttpContext c) {}

}
