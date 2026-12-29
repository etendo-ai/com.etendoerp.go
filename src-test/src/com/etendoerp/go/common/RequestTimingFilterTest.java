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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.List;

import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.ThreadContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.etendoerp.go.payment.TestLogCapture;

/**
 * Unit tests for {@link RequestTimingFilter}.
 *
 * <p>The filter is purely observational, so the tests assert two things: (1) it never
 * alters the request/response or the chain (it cannot "clobber" or break anything), and
 * (2) the slow-request branch fires — emitting the method and URL — only when the elapsed
 * time exceeds the threshold. The threshold-injectable constructor lets the slow path be
 * exercised deterministically without waiting the production 10s cadence.
 *
 * @covers com.etendoerp.go.common.RequestTimingFilter
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RequestTimingFilterTest {

  // Any positive elapsed time exceeds -1, so the slow branch always fires.
  private static final long ALWAYS_SLOW = -1L;
  // No real request takes longer than this, so the slow branch never fires.
  private static final long NEVER_SLOW = Long.MAX_VALUE;

  @Mock
  private HttpServletRequest httpRequest;
  @Mock
  private HttpServletResponse httpResponse;
  @Mock
  private FilterChain chain;

  @Test
  @DisplayName("Always delegates; the response only gets the request id header (clobbers nothing)")
  void passesThroughUnchangedAndDoesNotTouchResponse() throws Exception {
    RequestTimingFilter filter = new RequestTimingFilter(NEVER_SLOW);

    filter.doFilter(httpRequest, httpResponse, chain);

    // The exact same instances flow down the chain, exactly once.
    verify(chain, times(1)).doFilter(httpRequest, httpResponse);
    // A fast request is never inspected and the response is never written to.
    verify(httpRequest, never()).getMethod();
    verify(httpRequest, never()).getRequestURI();
    verify(httpResponse).setHeader(eq("X-Request-Id"), anyString());
    verifyNoMoreInteractions(httpResponse);
  }

  @Test
  @DisplayName("isLlmBackedRequest: only the support-chat POSTs and the Copilot tool call wait on an LLM turn")
  void isLlmBackedRequestMatchesOnlyTheChatPosts() {
    assertTrue(RequestTimingFilter.isLlmBackedRequest("POST", "/etendo/sws/support/conversations"));
    assertTrue(RequestTimingFilter.isLlmBackedRequest("POST", "/etendo/sws/support/conversations/"));
    assertTrue(RequestTimingFilter.isLlmBackedRequest("POST",
        "/etendo/sws/support/conversations/abc/messages"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest("GET", "/etendo/sws/support/conversations"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest("GET",
        "/etendo/sws/support/conversations/abc/messages"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest("POST",
        "/etendo/sws/support/conversations/abc/rating"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest("POST",
        "/etendo/sws/support/conversations/abc/close"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest("POST",
        "/etendo/sws/support/conversations/abc/escalate"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest("POST", "/etendo/sws/support/jira-webhook"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest("POST", "/etendo/sws/go/onboarding"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest(null, null));
    // ETP-6554: the invoice OCR's Copilot tool call takes up to its 55 s timeout.
    assertTrue(RequestTimingFilter.isLlmBackedRequest("POST", "/etendo/sws/copilot/executeTool"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest("GET", "/etendo/sws/copilot/executeTool"));
    assertFalse(RequestTimingFilter.isLlmBackedRequest("POST", "/etendo/sws/copilot/file"));
  }

  @Test
  @DisplayName("A slow LLM-backed chat request under the LLM threshold is not reported")
  void llmRequestUnderTheLlmThresholdIsNotReported() throws Exception {
    when(httpRequest.getMethod()).thenReturn("POST");
    when(httpRequest.getRequestURI()).thenReturn("/etendo/sws/support/conversations/abc/messages");

    new RequestTimingFilter(ALWAYS_SLOW, NEVER_SLOW).doFilter(httpRequest, httpResponse, chain);

    // getQueryString() is read only when the log line is built, so it stands for "not logged".
    verify(httpRequest, never()).getQueryString();
  }

  @Test
  @DisplayName("Non-LLM routes keep the general threshold, even when the LLM one is far higher")
  void otherRoutesKeepTheGeneralThreshold() throws Exception {
    when(httpRequest.getMethod()).thenReturn("POST");
    when(httpRequest.getRequestURI()).thenReturn("/etendo/sws/go/onboarding");
    new RequestTimingFilter(ALWAYS_SLOW, NEVER_SLOW).doFilter(httpRequest, httpResponse, chain);
    verify(httpRequest).getQueryString();
  }

  @Test
  @DisplayName("Support-chat GET and rating POST keep the general threshold")
  void chatReadsAndRatingKeepTheGeneralThreshold() throws Exception {
    when(httpRequest.getMethod()).thenReturn("GET");
    when(httpRequest.getRequestURI()).thenReturn("/etendo/sws/support/conversations");
    new RequestTimingFilter(ALWAYS_SLOW, NEVER_SLOW).doFilter(httpRequest, httpResponse, chain);
    verify(httpRequest, times(1)).getQueryString();

    when(httpRequest.getMethod()).thenReturn("POST");
    when(httpRequest.getRequestURI()).thenReturn("/etendo/sws/support/conversations/abc/rating");
    new RequestTimingFilter(ALWAYS_SLOW, NEVER_SLOW).doFilter(httpRequest, httpResponse, chain);
    verify(httpRequest, times(2)).getQueryString();
  }

  @Test
  @DisplayName("An LLM-backed request over the LLM threshold is still reported")
  void llmRequestOverTheLlmThresholdIsReported() throws Exception {
    when(httpRequest.getMethod()).thenReturn("POST");
    when(httpRequest.getRequestURI()).thenReturn("/etendo/sws/support/conversations");

    new RequestTimingFilter(ALWAYS_SLOW, ALWAYS_SLOW).doFilter(httpRequest, httpResponse, chain);

    verify(httpRequest).getQueryString();
  }

  @Test
  @DisplayName("Slow request is reported with HTTP method and request URI")
  void slowRequestLogsMethodAndUrl() throws Exception {
    when(httpRequest.getMethod()).thenReturn("POST");
    when(httpRequest.getRequestURI()).thenReturn("/sws/go/onboarding");
    when(httpRequest.getQueryString()).thenReturn(null);
    RequestTimingFilter filter = new RequestTimingFilter(ALWAYS_SLOW);

    filter.doFilter(httpRequest, httpResponse, chain);

    verify(chain, times(1)).doFilter(httpRequest, httpResponse);
    // The slow branch builds the log line from the method and URI.
    verify(httpRequest).getMethod();
    verify(httpRequest).getRequestURI();
    // Even when reporting, the response only gets the request id header.
    verify(httpResponse).setHeader(eq("X-Request-Id"), anyString());
    verifyNoMoreInteractions(httpResponse);
  }

  @Test
  @DisplayName("Slow request with a query string includes it in the reported URL")
  void slowRequestIncludesQueryString() throws Exception {
    when(httpRequest.getMethod()).thenReturn("GET");
    when(httpRequest.getRequestURI()).thenReturn("/sws/neo/sales-order");
    when(httpRequest.getQueryString()).thenReturn("status=open&limit=50");
    RequestTimingFilter filter = new RequestTimingFilter(ALWAYS_SLOW);

    filter.doFilter(httpRequest, httpResponse, chain);

    verify(httpRequest).getQueryString();
    verify(httpRequest).getRequestURI();
  }

  @Test
  @DisplayName("An exception from the chain propagates unchanged and is still timed")
  void exceptionFromChainPropagatesUnchanged() throws Exception {
    ServletException boom = new ServletException("downstream failure");
    org.mockito.Mockito.doThrow(boom).when(chain).doFilter(httpRequest, httpResponse);
    when(httpRequest.getMethod()).thenReturn("POST");
    when(httpRequest.getRequestURI()).thenReturn("/sws/go/onboarding");
    RequestTimingFilter filter = new RequestTimingFilter(ALWAYS_SLOW);

    // The filter neither swallows nor wraps the downstream error.
    ServletException thrown = assertThrows(ServletException.class,
        () -> filter.doFilter(httpRequest, httpResponse, chain));
    org.junit.jupiter.api.Assertions.assertSame(boom, thrown);
    verify(chain, times(1)).doFilter(httpRequest, httpResponse);
  }

  @Test
  @DisplayName("A non-HTTP request on the slow path does not throw")
  void nonHttpRequestDoesNotThrowOnSlowPath() throws Exception {
    ServletRequest plainRequest = org.mockito.Mockito.mock(ServletRequest.class);
    ServletResponse plainResponse = org.mockito.Mockito.mock(ServletResponse.class);
    RequestTimingFilter filter = new RequestTimingFilter(ALWAYS_SLOW);

    assertDoesNotThrow(() -> filter.doFilter(plainRequest, plainResponse, chain));
    verify(chain, times(1)).doFilter(plainRequest, plainResponse);
    // No HttpServletRequest casting happened, so nothing was inspected on it.
    verifyNoInteractions(plainResponse);
  }

  @Test
  @DisplayName("init() and destroy() are safe no-ops")
  void initAndDestroyAreSafe() {
    RequestTimingFilter filter = new RequestTimingFilter();
    FilterConfig config = org.mockito.Mockito.mock(FilterConfig.class);

    assertDoesNotThrow(() -> filter.init(config));
    assertDoesNotThrow(filter::destroy);
  }

  @Test
  @DisplayName("The default (no-arg) constructor wires the production threshold")
  void defaultConstructorDoesNotReportFastRequest() throws IOException, ServletException {
    // Built via the no-arg constructor (10s threshold); a fast mock request must not report.
    RequestTimingFilter filter = new RequestTimingFilter();

    filter.doFilter(httpRequest, httpResponse, chain);

    verify(chain, times(1)).doFilter(httpRequest, httpResponse);
    verify(httpRequest, never()).getMethod();
  }

  // --- onboarding has its own threshold ---------------------------------------------------------

  private static final long DEFAULT_MS = 10_000L;
  private static final long ONBOARDING_MS = 120_000L;
  private static final long LLM_MS = 60_000L;

  @Test
  @DisplayName("POST /sws/go/onboarding is compared against the onboarding threshold")
  void onboardingStreamUsesItsOwnThreshold() {
    RequestTimingFilter filter = new RequestTimingFilter();

    assertEquals(ONBOARDING_MS,
        filter.thresholdMillisFor("POST", "/etendo/sws/go/onboarding", "/etendo"));
  }

  @Test
  @DisplayName("The onboarding route matches with a trailing slash and without a context path")
  void onboardingStreamTrailingSlashMatches() {
    RequestTimingFilter filter = new RequestTimingFilter();

    assertEquals(ONBOARDING_MS,
        filter.thresholdMillisFor("POST", "/etendo/sws/go/onboarding/", "/etendo"));
    assertEquals(ONBOARDING_MS, filter.thresholdMillisFor("post", "/sws/go/onboarding", null));
  }

  @Test
  @DisplayName("Onboarding sub-paths, other methods and other endpoints keep the default threshold")
  void everythingElseKeepsDefaultThreshold() {
    RequestTimingFilter filter = new RequestTimingFilter();

    assertEquals(DEFAULT_MS,
        filter.thresholdMillisFor("POST", "/etendo/sws/go/onboarding/draft", "/etendo"));
    assertEquals(DEFAULT_MS,
        filter.thresholdMillisFor("POST", "/etendo/sws/go/onboarding/first-steps", "/etendo"));
    assertEquals(DEFAULT_MS,
        filter.thresholdMillisFor("GET", "/etendo/sws/go/onboarding", "/etendo"));
    assertEquals(DEFAULT_MS,
        filter.thresholdMillisFor("POST", "/etendo/sws/neo/sales-order", "/etendo"));
    assertEquals(DEFAULT_MS, filter.thresholdMillisFor(null, null, null));
  }

  @Test
  @DisplayName("The support-chat turns keep the LLM threshold next to the onboarding one")
  void supportChatKeepsLlmThreshold() {
    RequestTimingFilter filter = new RequestTimingFilter();

    assertEquals(LLM_MS,
        filter.thresholdMillisFor("POST", "/etendo/sws/support/conversations", "/etendo"));
    assertEquals(LLM_MS, filter.thresholdMillisFor("POST",
        "/etendo/sws/support/conversations/abc/messages", "/etendo"));
  }

  @Test
  @DisplayName("An onboarding run under its own threshold is not reported even if the default is exceeded")
  void onboardingBelowOwnThresholdIsNotReported() throws Exception {
    when(httpRequest.getMethod()).thenReturn("POST");
    when(httpRequest.getRequestURI()).thenReturn("/etendo/sws/go/onboarding");
    when(httpRequest.getContextPath()).thenReturn("/etendo");
    RequestTimingFilter filter = new RequestTimingFilter(ALWAYS_SLOW, ALWAYS_SLOW, NEVER_SLOW);

    filter.doFilter(httpRequest, httpResponse, chain);

    verify(chain, times(1)).doFilter(httpRequest, httpResponse);
    verify(httpRequest, never()).getQueryString();
  }

  @Test
  @DisplayName("An onboarding run over its own threshold is still reported")
  void onboardingAboveOwnThresholdIsReported() throws Exception {
    when(httpRequest.getMethod()).thenReturn("POST");
    when(httpRequest.getRequestURI()).thenReturn("/etendo/sws/go/onboarding");
    when(httpRequest.getContextPath()).thenReturn("/etendo");
    RequestTimingFilter filter = new RequestTimingFilter(NEVER_SLOW, NEVER_SLOW, ALWAYS_SLOW);

    filter.doFilter(httpRequest, httpResponse, chain);

    verify(httpRequest).getQueryString();
  }

  // --- request id (ValerIA capa 2) ------------------------------------------------------------

  @AfterEach
  void clearThreadContext() {
    ThreadContext.clearMap();
  }

  @Test
  @DisplayName("The front's X-Request-Id is used, logged during the request and echoed back")
  void frontRequestIdIsUsedDuringTheRequestAndEchoed() throws Exception {
    when(httpRequest.getHeader("X-Request-Id")).thenReturn("3f2a9c1e-7b4d-4e8a-9f10-1234567890ab");
    String[] seen = new String[1];
    org.mockito.Mockito.doAnswer(inv -> {
      seen[0] = ThreadContext.get("rid");
      return null;
    }).when(chain).doFilter(httpRequest, httpResponse);

    new RequestTimingFilter(NEVER_SLOW).doFilter(httpRequest, httpResponse, chain);

    assertEquals("3f2a9c1e-7b4d-4e8a-9f10-1234567890ab", seen[0]);
    verify(httpResponse).setHeader("X-Request-Id", "3f2a9c1e-7b4d-4e8a-9f10-1234567890ab");
    // Pooled threads: nothing left behind for the next request.
    assertNull(ThreadContext.get("rid"));
  }

  @Test
  @DisplayName("A malformed front id is ignored in favour of the ALB trace root")
  void malformedIdFallsBackToAlbTraceRoot() {
    when(httpRequest.getHeader("X-Request-Id")).thenReturn("bad id\nwith newline");
    when(httpRequest.getHeader("X-Amzn-Trace-Id"))
        .thenReturn("Self=1-abc;Root=1-67891233-abcdef012345678912345678;Parent=x");

    assertEquals("1-67891233-abcdef012345678912345678",
        RequestTimingFilter.resolveRequestId(httpRequest));
  }

  @Test
  @DisplayName("Without any header a fresh UUID is generated")
  void noHeaderGeneratesUuid() {
    String id = RequestTimingFilter.resolveRequestId(httpRequest);

    assertTrue(id.matches("[0-9a-f-]{36}"), id);
  }

  @Test
  @DisplayName("A nested pass (forward/include) restores the outer request id")
  void nestedPassRestoresOuterId() throws Exception {
    ThreadContext.put("rid", "outer-request-id");
    when(httpRequest.getHeader("X-Request-Id")).thenReturn("inner-request-id");

    new RequestTimingFilter(NEVER_SLOW).doFilter(httpRequest, httpResponse, chain);

    assertEquals("outer-request-id", ThreadContext.get("rid"));
  }

  // --- slow-request detail (ETP-6560) ---------------------------------------------------------

  private static final String DETAIL_KEY = RequestTimingFilter.SLOW_REQUEST_DETAIL_ATTRIBUTE;

  /** Runs one slow request through the filter and returns the ERROR lines it logged. */
  private List<String> slowLines(Object detail, String method, String uri)
      throws Exception {
    when(httpRequest.getMethod()).thenReturn(method);
    when(httpRequest.getRequestURI()).thenReturn(uri);
    when(httpRequest.getAttribute(DETAIL_KEY)).thenReturn(detail);
    TestLogCapture capture = TestLogCapture.attachTo(RequestTimingFilter.class, Level.ERROR);
    try {
      new RequestTimingFilter(ALWAYS_SLOW).doFilter(httpRequest, httpResponse, chain);
      return capture.messagesAt(Level.ERROR);
    } finally {
      capture.detach();
    }
  }

  @Test
  @DisplayName("A servlet detail is appended in brackets to the one slow line")
  void slowRequestWithDetailAppendsItToTheLine() throws Exception {
    List<String> lines = slowLines(
        "mcp method=tools/call tool=etendo_list spec=sales-order", "POST", "/sws/mcp");

    assertEquals(1, lines.size());
    assertTrue(lines.get(0).contains(
        "POST /sws/mcp [mcp method=tools/call tool=etendo_list spec=sales-order] took"),
        lines.get(0));
  }

  @Test
  @DisplayName("Without a detail the slow line is exactly the historical message")
  void slowRequestWithoutDetailKeepsTheExactMessage() throws Exception {
    List<String> lines = slowLines(null, "POST", "/sws/go/onboarding");

    assertEquals(1, lines.size());
    assertTrue(lines.get(0).matches(
        "^Slow Etendo GO request: POST /sws/go/onboarding took \\d+ ms \\(threshold -1 ms\\)$"),
        lines.get(0));
  }

  private static final String LINE_DETAIL_KEY =
      RequestTimingFilter.SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE;

  @Test
  @DisplayName("A separate-line detail leaves the slow line unchanged and adds one warn with it")
  void separateLineDetailIsLoggedAsAWarnAfterTheUnchangedSlowLine() throws Exception {
    when(httpRequest.getMethod()).thenReturn("DELETE");
    when(httpRequest.getRequestURI()).thenReturn("/sws/neo/contacts/contact/ABC");
    when(httpRequest.getAttribute(LINE_DETAIL_KEY))
        .thenReturn("neo method=DELETE spec=contacts entity=contact remove=14210ms");
    TestLogCapture capture = TestLogCapture.attachTo(RequestTimingFilter.class, Level.WARN);
    try {
      new RequestTimingFilter(ALWAYS_SLOW).doFilter(httpRequest, httpResponse, chain);

      List<String> errors = capture.messagesAt(Level.ERROR);
      assertEquals(1, errors.size());
      assertTrue(errors.get(0).matches("^Slow Etendo GO request: DELETE "
          + "/sws/neo/contacts/contact/ABC took \\d+ ms \\(threshold -1 ms\\)$"), errors.get(0));
      List<String> warnings = capture.messagesAt(Level.WARN);
      assertEquals(1, warnings.size());
      assertTrue(warnings.get(0).matches("^Etendo GO slow-request detail: "
          + "\\[neo method=DELETE spec=contacts entity=contact remove=14210ms\\] "
          + "elapsed=\\d+ms threshold=-1ms$"), warnings.get(0));
    } finally {
      capture.detach();
    }
  }

  @Test
  @DisplayName("The separate detail line is cut at 200 chars and has no line breaks")
  void separateLineDetailIsBoundedAndControlCharsRemoved() throws Exception {
    StringBuilder big = new StringBuilder("neo method=x\nforged");
    while (big.length() < 500) {
      big.append('a');
    }
    when(httpRequest.getAttribute(LINE_DETAIL_KEY)).thenReturn(big.toString());
    TestLogCapture capture = TestLogCapture.attachTo(RequestTimingFilter.class, Level.WARN);
    try {
      new RequestTimingFilter(ALWAYS_SLOW).doFilter(httpRequest, httpResponse, chain);

      String line = capture.messagesAt(Level.WARN).get(0);
      String bracket = line.substring(line.indexOf('[') + 1, line.indexOf(']'));
      assertEquals(RequestTimingFilter.MAX_DETAIL_LENGTH, bracket.length());
      assertTrue(bracket.endsWith("..."), bracket);
      assertFalse(line.contains("\n"), line);
    } finally {
      capture.detach();
    }
  }

  @Test
  @DisplayName("A fast request never reads the separate-line detail nor warns")
  void fastRequestNeverReadsTheSeparateLineDetail() throws Exception {
    TestLogCapture capture = TestLogCapture.attachTo(RequestTimingFilter.class, Level.WARN);
    try {
      new RequestTimingFilter(NEVER_SLOW).doFilter(httpRequest, httpResponse, chain);
      assertTrue(capture.messagesAt(Level.WARN).isEmpty());
    } finally {
      capture.detach();
    }
    verify(httpRequest, never()).getAttribute(LINE_DETAIL_KEY);
  }

  @Test
  @DisplayName("A blank or non-String detail is ignored")
  void blankOrNonStringDetailIsIgnored() throws Exception {
    for (Object ignored : new Object[] {"   ", "", 42}) {
      List<String> lines = slowLines(ignored, "POST", "/sws/mcp");
      assertEquals(1, lines.size());
      assertTrue(!lines.get(0).contains("["), lines.get(0));
    }
  }

  @Test
  @DisplayName("An overlong detail is cut at 200 chars with a visible marker, no line breaks")
  void overlongDetailIsTruncatedAndControlCharsRemoved() throws Exception {
    StringBuilder big = new StringBuilder("mcp method=x\nforged");
    while (big.length() < 500) {
      big.append('a');
    }

    List<String> lines = slowLines(big.toString(), "POST", "/sws/mcp");

    String line = lines.get(0);
    String bracket = line.substring(line.indexOf('[') + 1, line.indexOf(']'));
    assertEquals(RequestTimingFilter.MAX_DETAIL_LENGTH, bracket.length());
    assertTrue(bracket.endsWith("..."), bracket);
    assertTrue(!line.contains("\n"), line);
  }

  @Test
  @DisplayName("A fast request logs nothing and never reads the detail")
  void fastRequestNeverReadsTheDetail() throws Exception {
    TestLogCapture capture = TestLogCapture.attachTo(RequestTimingFilter.class, Level.ERROR);
    try {
      new RequestTimingFilter(NEVER_SLOW).doFilter(httpRequest, httpResponse, chain);
      assertTrue(capture.messagesAt(Level.ERROR).isEmpty());
    } finally {
      capture.detach();
    }
    verify(httpRequest, never()).getAttribute(DETAIL_KEY);
  }
}
