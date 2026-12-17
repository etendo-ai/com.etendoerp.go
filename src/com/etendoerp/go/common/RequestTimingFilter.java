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
 * <p>{@code POST /sws/go/onboarding} has its own, longer threshold
 * ({@link #ONBOARDING_THRESHOLD_SECONDS}): it provisions a whole tenant synchronously and streams
 * NDJSON with a heartbeat, so 14-30 s is its normal duration. A run beyond that threshold is still
 * reported.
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
 *
 * <p>A servlet may add context to the slow-request line through the request attribute
 * {@link #SLOW_REQUEST_DETAIL_ATTRIBUTE}, or on a separate {@code warn} line through
 * {@link #SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE}; the filter itself never reads the body.</p>
 */
@WebFilter(urlPatterns = "/*")
public class RequestTimingFilter implements Filter {

  private static final Logger log = LogManager.getLogger(RequestTimingFilter.class);

  /**
   * Slow-request threshold, expressed in SECONDS. This is the single knob to tune: set it
   * to the number of seconds beyond which a request is considered slow. Kept above the
   * latency of normal CRUD calls so only genuinely slow requests show up.
   */
  private static final long SLOW_REQUEST_THRESHOLD_SECONDS = 10L;

  /**
   * Slow-request threshold, in SECONDS, for the requests that wait on an LLM turn (ValerIA support
   * chat: create a conversation, send a message; the Copilot tool call behind the invoice OCR). The
   * 10 s threshold is sized for a normal CRUD call; a turn depends on the external model's
   * inference time, so its normal budget is longer.
   */
  private static final long LLM_REQUEST_THRESHOLD_SECONDS = 60L;

  private static final String SUPPORT_CONVERSATIONS_PATH = "/sws/support/conversations"; // NOSONAR java:S1075 - route path, not a URL
  /** Copilot tool call (invoice OCR, ETP-6554), bounded by copilot.executeTool.timeout.seconds (55 s). */
  private static final String COPILOT_EXECUTE_TOOL_PATH = "/sws/copilot/executeTool"; // NOSONAR java:S1075 - route path, not a URL

  /**
   * Slow-request threshold of the onboarding stream, in SECONDS (ETP-6482). Production runs take
   * 14-30 s; this is the single knob for what counts as an abnormal one.
   */
  static final long ONBOARDING_THRESHOLD_SECONDS = 120L;
  static final String ONBOARDING_STREAM_PATH = "/sws/go/onboarding"; // NOSONAR java:S1075 - fixed path of the servlet mapping, not a configurable URL

  /**
   * Optional request attribute: a servlet can set it to a short {@link String} summary of the
   * call (no arguments, record ids or customer data) so the slow-request line says what was slow.
   * Read only when the request is slow; absent or blank leaves the line unchanged.
   */
  public static final String SLOW_REQUEST_DETAIL_ATTRIBUTE =
      "com.etendoerp.go.slowRequestDetail";
  /**
   * Like {@link #SLOW_REQUEST_DETAIL_ATTRIBUTE}, but the summary goes on a second {@code warn}
   * line and the slow line keeps its exact text, so what the log pipeline parses from it (duration,
   * message key) does not change (ETP-6750). It is logged on the same thread right after the slow
   * line, with the same elapsed time.
   */
  public static final String SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE =
      "com.etendoerp.go.slowRequestDetailLine";
  /** Upper bound of the detail, marker included; a cut detail ends in {@code ...}. */
  static final int MAX_DETAIL_LENGTH = 200;
  private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]");

  static final String REQUEST_ID_HEADER = "X-Request-Id";
  static final String MDC_KEY = "rid";
  private static final String AMZN_TRACE_HEADER = "X-Amzn-Trace-Id";
  /** Only short ids made of safe characters: the value ends up in every log line. */
  private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9._-]{8,64}");
  private static final Pattern AMZN_ROOT = Pattern.compile("Root=([A-Za-z0-9-]{8,64})");

  private final long thresholdMillis;
  private final long llmThresholdMillis;
  private final long onboardingThresholdMillis;
  /** The lowest threshold in force: a request faster than this is never inspected. */
  private final long minThresholdMillis;

  /** Production constructor used by the servlet container (no-arg). */
  public RequestTimingFilter() {
    this(SLOW_REQUEST_THRESHOLD_SECONDS * 1000L, LLM_REQUEST_THRESHOLD_SECONDS * 1000L,
        ONBOARDING_THRESHOLD_SECONDS * 1000L);
  }

  /** One threshold for every request (package-private, milliseconds) so tests need not wait. */
  RequestTimingFilter(long thresholdMillis) {
    this(thresholdMillis, thresholdMillis, thresholdMillis);
  }

  /**
   * General and LLM thresholds injectable (package-private, milliseconds); the onboarding stream
   * keeps the general one.
   */
  RequestTimingFilter(long thresholdMillis, long llmThresholdMillis) {
    this(thresholdMillis, llmThresholdMillis, thresholdMillis);
  }

  /** Every threshold injectable (package-private, milliseconds). */
  RequestTimingFilter(long thresholdMillis, long llmThresholdMillis,
      long onboardingThresholdMillis) {
    this.thresholdMillis = thresholdMillis;
    this.llmThresholdMillis = llmThresholdMillis;
    this.onboardingThresholdMillis = onboardingThresholdMillis;
    this.minThresholdMillis = Math.min(thresholdMillis,
        Math.min(llmThresholdMillis, onboardingThresholdMillis));
  }

  @Override
  public void init(FilterConfig filterConfig) throws ServletException {
    log.info("RequestTimingFilter initialized (slow-request threshold = {} s, LLM threshold = {} s,"
        + " onboarding = {} s)", thresholdMillis / 1000L, llmThresholdMillis / 1000L,
        onboardingThresholdMillis / 1000L);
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
      // The request is only inspected once it is slower than the lowest threshold in force.
      if (elapsedMillis > minThresholdMillis && request instanceof HttpServletRequest) {
        HttpServletRequest httpReq = (HttpServletRequest) request;
        String method = httpReq.getMethod();
        String uri = httpReq.getRequestURI();
        long limit = thresholdMillisFor(method, uri, httpReq.getContextPath());
        if (elapsedMillis > limit) {
          logSlowRequest(httpReq, method, uri, elapsedMillis, limit);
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

  /** Logs the slow line and, when the servlet published one, its separate detail line. */
  private static void logSlowRequest(HttpServletRequest httpReq, String method, String uri,
      long elapsedMillis, long limit) {
    String detail = readDetail(httpReq, SLOW_REQUEST_DETAIL_ATTRIBUTE);
    if (detail == null) {
      log.error("Slow Etendo GO request: {} {} took {} ms (threshold {} ms)",
          method, buildFullUrl(uri, httpReq.getQueryString()), elapsedMillis, limit);
    } else {
      log.error("Slow Etendo GO request: {} {} [{}] took {} ms (threshold {} ms)",
          method, buildFullUrl(uri, httpReq.getQueryString()), detail, elapsedMillis, limit);
    }
    String detailLine = readDetail(httpReq, SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE);
    if (detailLine != null) {
      // warn, not error: it must not count as a second error. Must not repeat the slow
      // line's text either, so searches on it keep counting one line per request.
      // elapsed= pairs it with the slow line: the production layout does not print the rid.
      log.warn("Etendo GO slow-request detail: [{}] elapsed={}ms threshold={}ms", detailLine,
          elapsedMillis, limit);
    }
  }

  /**
   * The slow-request threshold for this request: the onboarding one for the onboarding stream
   * (see {@link #isOnboardingStream}), the LLM one for the support-chat turns (see
   * {@link #isLlmBackedRequest}), the general one otherwise. Never throws: it runs in the
   * {@code finally} of {@link #doFilter}.
   */
  long thresholdMillisFor(String method, String uri, String contextPath) {
    if (isOnboardingStream(method, uri, contextPath)) {
      return onboardingThresholdMillis;
    }
    if (isLlmBackedRequest(method, uri)) {
      return llmThresholdMillis;
    }
    return thresholdMillis;
  }

  /**
   * True only for {@code POST <context>/sws/go/onboarding}, with or without a trailing slash, as
   * {@code EtendoGoJwtServlet} matches it. Sub-paths ({@code /draft}, {@code /first-steps}) and
   * other methods are not the stream.
   */
  private static boolean isOnboardingStream(String method, String uri, String contextPath) {
    if (uri == null || !"POST".equalsIgnoreCase(method)) {
      return false;
    }
    String path = contextPath != null && uri.startsWith(contextPath)
        ? uri.substring(contextPath.length()) : uri;
    return ONBOARDING_STREAM_PATH.equals(path) || (ONBOARDING_STREAM_PATH + "/").equals(path);
  }

  /**
   * True only for the POSTs that wait on an LLM turn: the two support-chat ones, create a
   * conversation ({@code POST .../sws/support/conversations}) and send a message
   * ({@code POST .../sws/support/conversations/{id}/messages}), and the Copilot tool call
   * ({@code POST .../sws/copilot/executeTool}, ETP-6554). Rating, close, reopen, escalate,
   * the Jira webhook, internal routes and every GET keep the general threshold.
   */
  static boolean isLlmBackedRequest(String method, String uri) {
    if (!"POST".equals(method) || uri == null) {
      return false;
    }
    if (uri.endsWith(SUPPORT_CONVERSATIONS_PATH) || uri.endsWith(SUPPORT_CONVERSATIONS_PATH + "/")
        || uri.endsWith(COPILOT_EXECUTE_TOOL_PATH)) {
      return true;
    }
    return uri.contains(SUPPORT_CONVERSATIONS_PATH + "/") && uri.endsWith("/messages");
  }

  /** The servlet's detail, control characters removed and bounded; null when absent or blank. */
  static String readDetail(HttpServletRequest req, String attribute) {
    Object raw = req.getAttribute(attribute);
    if (!(raw instanceof String)) {
      return null;
    }
    String detail = CONTROL_CHARS.matcher((String) raw).replaceAll("?").trim();
    if (detail.isEmpty()) {
      return null;
    }
    return detail.length() <= MAX_DETAIL_LENGTH ? detail
        : detail.substring(0, MAX_DETAIL_LENGTH - 3) + "...";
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
