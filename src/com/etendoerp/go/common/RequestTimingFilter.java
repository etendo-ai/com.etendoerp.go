/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance with
 * the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.common;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.annotation.WebFilter;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.ThreadContext;

/**
 * Measures wall-clock time for every Etendo GO HTTP request and emits a single
 * informational {@code log.error} when a request takes longer than
 * {@link #SLOW_REQUEST_THRESHOLD_SECONDS}, or {@link #LLM_REQUEST_THRESHOLD_SECONDS} for the
 * LLM-backed support chat routes (see {@link #isLlmBackedRequest}). The log line identifies the HTTP method and
 * the full URL (with query string) so slow endpoints can be spotted without enabling
 * per-class debug logging.
 *
 * <p>It is purely observational: the request always proceeds down the chain unchanged
 * and the timing is taken in a {@code finally} block, so even failed requests are
 * reported. Mapped to {@code /*} so it covers every endpoint served by the webapp
 * (all Etendo GO servlets and any other request reaching this context).
 *
 * <p>It also gives every request an id (ValerIA "capa 2"): the front sends
 * {@value #REQUEST_ID_HEADER} on each call; when absent or malformed, the ALB's
 * {@code X-Amzn-Trace-Id} root is used, else a fresh UUID. The id goes into the log4j
 * {@link ThreadContext} under {@value #MDC_KEY} (printed at the end of every log line of the
 * request by log4j2-web.xml) and back to the browser in the same response header, so a failed
 * call seen by the user — and by the support chat — can be found in the server logs.</p>
 */
@WebFilter(urlPatterns = "/*")
public class RequestTimingFilter implements Filter {

  private static final Logger log = LogManager.getLogger(RequestTimingFilter.class);

  /**
   * Slow-request threshold, expressed in SECONDS. This is the single knob to tune: set it
   * to the number of seconds beyond which a request is considered slow. Kept above the
   * latency of normal CRUD calls so only genuinely slow requests (e.g. onboarding) show up.
   */
  private static final long SLOW_REQUEST_THRESHOLD_SECONDS = 10L;

  /**
   * Slow-request threshold, in SECONDS, for the requests that wait on an LLM turn (ValerIA support
   * chat: create a conversation, send a message). The 10 s threshold is sized for a normal CRUD
   * call; a turn depends on the external ADK's inference time, so its normal budget is longer.
   */
  private static final long LLM_REQUEST_THRESHOLD_SECONDS = 60L;

  private static final String SUPPORT_CONVERSATIONS_PATH = "/sws/support/conversations"; // NOSONAR java:S1075 - route path, not a URL

  static final String REQUEST_ID_HEADER = "X-Request-Id";
  static final String MDC_KEY = "rid";
  private static final String AMZN_TRACE_HEADER = "X-Amzn-Trace-Id";
  /** Only short ids made of safe characters: the value ends up in every log line. */
  private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9._-]{8,64}");
  private static final Pattern AMZN_ROOT = Pattern.compile("Root=([A-Za-z0-9-]{8,64})");

  private final long thresholdMillis;
  private final long llmThresholdMillis;

  /** Production constructor used by the servlet container (no-arg). */
  public RequestTimingFilter() {
    this(SLOW_REQUEST_THRESHOLD_SECONDS * 1000L, LLM_REQUEST_THRESHOLD_SECONDS * 1000L);
  }

  /** Threshold-injectable variant (package-private, milliseconds) so tests need not wait. */
  RequestTimingFilter(long thresholdMillis) {
    this(thresholdMillis, thresholdMillis);
  }

  /**
   * Both thresholds injectable (package-private, milliseconds). {@code llmThresholdMillis} must
   * not be lower than {@code thresholdMillis}: the cheap first check in {@link #doFilter} uses
   * the general threshold only.
   */
  RequestTimingFilter(long thresholdMillis, long llmThresholdMillis) {
    this.thresholdMillis = thresholdMillis;
    this.llmThresholdMillis = llmThresholdMillis;
  }

  @Override
  public void init(FilterConfig filterConfig) throws ServletException {
    log.info("RequestTimingFilter initialized (slow-request threshold = {} s, LLM threshold = {} s)",
        thresholdMillis / 1000L, llmThresholdMillis / 1000L);
  }

  @Override
  public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    long startNanos = System.nanoTime();
    String previousId = ThreadContext.get(MDC_KEY);
    if (request instanceof HttpServletRequest) {
      String requestId = resolveRequestId((HttpServletRequest) request);
      ThreadContext.put(MDC_KEY, requestId);
      if (response instanceof HttpServletResponse) {
        ((HttpServletResponse) response).setHeader(REQUEST_ID_HEADER, requestId);
      }
    }
    try {
      chain.doFilter(request, response);
    } finally {
      long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
      if (elapsedMillis > thresholdMillis && request instanceof HttpServletRequest) {
        HttpServletRequest httpReq = (HttpServletRequest) request;
        String method = httpReq.getMethod();
        String uri = httpReq.getRequestURI();
        long effectiveMillis = isLlmBackedRequest(method, uri) ? llmThresholdMillis : thresholdMillis;
        if (elapsedMillis > effectiveMillis) {
          log.error("Slow Etendo GO request: {} {} took {} ms (threshold {} ms)",
              method, buildFullUrl(uri, httpReq.getQueryString()), elapsedMillis, effectiveMillis);
        }
      }
      // Pooled threads: never let an id leak into the next request (forwards/includes re-enter
      // the filter on the same thread, so restore rather than blindly remove).
      if (previousId == null) {
        ThreadContext.remove(MDC_KEY);
      } else {
        ThreadContext.put(MDC_KEY, previousId);
      }
    }
  }

  /**
   * True only for the two support-chat POSTs that wait on an LLM turn: create a conversation
   * ({@code POST .../sws/support/conversations}) and send a message
   * ({@code POST .../sws/support/conversations/{id}/messages}). Rating, close, reopen, escalate,
   * the Jira webhook, internal routes and every GET keep the general threshold.
   */
  static boolean isLlmBackedRequest(String method, String uri) {
    if (!"POST".equals(method) || uri == null) {
      return false;
    }
    if (uri.endsWith(SUPPORT_CONVERSATIONS_PATH) || uri.endsWith(SUPPORT_CONVERSATIONS_PATH + "/")) {
      return true;
    }
    return uri.contains(SUPPORT_CONVERSATIONS_PATH + "/") && uri.endsWith("/messages");
  }

  /** The front's id if well-formed, else the ALB trace root, else a new UUID. */
  static String resolveRequestId(HttpServletRequest req) {
    String fromFront = req.getHeader(REQUEST_ID_HEADER);
    if (fromFront != null && VALID_ID.matcher(fromFront).matches()) {
      return fromFront;
    }
    String trace = req.getHeader(AMZN_TRACE_HEADER);
    if (trace != null) {
      java.util.regex.Matcher m = AMZN_ROOT.matcher(trace);
      if (m.find()) {
        return m.group(1);
      }
    }
    return UUID.randomUUID().toString();
  }

  @Override
  public void destroy() {
    // no-op
  }

  private static String buildFullUrl(String uri, String query) {
    return query == null ? uri : uri + "?" + query;
  }
}
