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

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.ThreadContext;

/**
 * ETP-5646 — the per-request logging context (log4j2 {@link ThreadContext}, the "MDC") of a
 * first-party NEO request: request id, validated feature key, and the authenticated opaque user
 * and tenant ids.
 *
 * <p>Every key is set by {@link NeoRequestContextFilter} and removed in its {@code finally}, so a
 * pooled Tomcat thread never carries one request's context into the next, whether the request
 * ends normally, with an error status or with an exception. A thread started by a request does
 * not inherit it: wrap its work with {@link #wrap(Runnable)}, which restores the snapshot for the
 * task and puts back what the thread held before afterwards.</p>
 *
 * <p>Values are internal identifiers only (no name, e-mail, payload or secret). The Datadog Java
 * agent writes its own {@code dd.trace_id} / {@code dd.span_id} keys into the same context when
 * it is attached; this class never sets or clears them.</p>
 */
public final class NeoRequestLogContext {

  /** Id of the request: the caller's well-formed {@code X-Request-Id}, else a random UUID. */
  public static final String REQUEST_ID = "request_id";
  /** Validated feature key ({@link NeoFeatureContext}); attribution only. */
  public static final String FEATURE_KEY = "feature_key";
  /** Coarse operation of the request: {@code read} or {@code write}. */
  public static final String OPERATION = "operation";
  /** Authenticated {@code AD_User_ID}, bound by the server-side authentication. */
  public static final String AD_USER_ID = "ad_user_id";
  /** Authenticated {@code AD_Client_ID}, bound by the server-side authentication. */
  public static final String AD_CLIENT_ID = "ad_client_id";
  /** W3C trace id of the browser's {@code traceparent}, when well formed. */
  public static final String FRONTEND_TRACE_ID = "frontend_trace_id";

  /** ETP-6278: spec name of the NEO route being served (or the MCP tool's spec). */
  public static final String NEO_SPEC = "neo_spec";
  /** ETP-6278: entity name of the NEO route being served, when the route has one. */
  public static final String NEO_ENTITY = "neo_entity";

  /** The keys this class owns, and the only ones it clears. */
  static final String[] KEYS = { REQUEST_ID, FEATURE_KEY, OPERATION, AD_USER_ID, AD_CLIENT_ID,
      FRONTEND_TRACE_ID, NEO_SPEC, NEO_ENTITY };

  private static final Pattern OPAQUE_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

  private NeoRequestLogContext() {
  }

  /**
   * Binds the authenticated identity of the current request. Called from the server-side
   * authentication, never from request input. An id that is not a plain opaque identifier is
   * skipped. A no-op outside a request that {@link NeoRequestContextFilter} opened.
   *
   * @param userId the {@code AD_User_ID}
   * @param clientId the {@code AD_Client_ID}
   */
  public static void bindIdentity(String userId, String clientId) {
    if (ThreadContext.get(REQUEST_ID) == null) {
      return;
    }
    putOpaque(AD_USER_ID, userId);
    putOpaque(AD_CLIENT_ID, clientId);
  }

  static void put(String key, String value) {
    if (StringUtils.isNotEmpty(value)) {
      ThreadContext.put(key, value);
    }
  }

  private static void putOpaque(String key, String value) {
    if (isOpaque(value)) {
      ThreadContext.put(key, value);
    } else {
      ThreadContext.remove(key);
    }
  }

  /**
   * Whether a value is a plain opaque identifier ({@code [A-Za-z0-9_-]{1,64}}): the only kind of
   * value this class, and the write-failure log context, put in a log line.
   *
   * @param value the candidate
   * @return true when it is safe to log
   */
  public static boolean isOpaque(String value) {
    return value != null && OPAQUE_ID.matcher(value).matches();
  }

  /**
   * ETP-6278 — opens the route scope of a NEO request: the spec and entity it serves. A value
   * that is null or not an opaque id is not put. On {@code close()} the values the thread held
   * before are restored (or the keys removed), so scopes nest and a pooled thread never keeps a
   * route, also when the dispatch throws. Works with or without {@link NeoRequestContextFilter}.
   *
   * @param spec the spec name, or null
   * @param entity the entity name, or null
   * @return the scope; close it in a try-with-resources
   */
  public static Scope route(String spec, String entity) {
    String previousSpec = ThreadContext.get(NEO_SPEC);
    String previousEntity = ThreadContext.get(NEO_ENTITY);
    putOpaque(NEO_SPEC, spec);
    putOpaque(NEO_ENTITY, entity);
    return () -> {
      restore(NEO_SPEC, previousSpec);
      restore(NEO_ENTITY, previousEntity);
    };
  }

  /** A route scope: an {@link AutoCloseable} whose {@code close()} throws nothing. */
  public interface Scope extends AutoCloseable {
    @Override
    void close();
  }

  private static void restore(String key, String previous) {
    if (previous == null) {
      ThreadContext.remove(key);
    } else {
      ThreadContext.put(key, previous);
    }
  }

  /** Removes every key this class owns from the current thread. */
  public static void clear() {
    for (String key : KEYS) {
      ThreadContext.remove(key);
    }
  }

  /**
   * Wraps work handed to another thread: the request's keys are restored for the task and
   * removed afterwards, also when it throws.
   *
   * @param task the work
   * @return the wrapped work
   */
  public static Runnable wrap(Runnable task) {
    Map<String, String> snapshot = ThreadContext.getImmutableContext();
    return () -> {
      // Remember what the running thread already holds: a caller-runs executor runs the task on
      // the request's own thread, whose context must survive the task.
      Map<String, String> previous = new HashMap<>();
      for (String key : KEYS) {
        String old = ThreadContext.get(key);
        if (old != null) {
          previous.put(key, old);
        }
        String value = snapshot.get(key);
        if (value != null) {
          ThreadContext.put(key, value);
        }
      }
      try {
        task.run();
      } finally {
        clear();
        previous.forEach(ThreadContext::put);
      }
    };
  }
}
