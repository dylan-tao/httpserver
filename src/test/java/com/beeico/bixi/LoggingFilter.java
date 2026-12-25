package com.beeico.bixi;

import com.beeico.bixi.api.AbstractFilter;
import com.beeico.bixi.api.AbstractHttpContext;
import com.beeico.bixi.api.HttpExchange;

import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;
import java.util.logging.Logger;

public class LoggingFilter extends AbstractFilter {

  private final Logger logger;

  private final DateFormat df;

  public LoggingFilter(Logger logger) {
    df = DateFormat.getDateTimeInstance();
    this.logger = logger;
  }

  /**
   * The filter's implementation, which is invoked by the server
   */
  public void doFilter(HttpExchange t, AbstractFilter.Chain chain) throws IOException {
    chain.doFilter(t);
    String s = df.format(new Date());
    s = s + " " + t.getRequestMethod() + " " + t.target().rawTarget() + " ";
    s = s + " " + t.getResponseCode() + " " + t.getRemoteAddress();
    logger.info(s);
  }

  public void init(AbstractHttpContext ctx) {
    // no-op
  }

  public String description() {
    return "Request logger";
  }

  public void destroy(AbstractHttpContext c) {
    // no-op
  }

}
