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

package com.etendoerp.go.support;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * What the Copilot gets beyond the manual when it answers support itself (plan 11-30, F3): the
 * product roadmap and the open issues (known failures), the team's known-errors catalogue, and the
 * server log of the user's failed requests. Port of ValerIA's {@code github_tools.py},
 * {@code known_errors.py} and {@code backend_logs.py}; the entry point of
 * {@code POST /sws/support/diagnostics}.
 *
 * <p>Everything leaves here already filtered and masked (no issue numbers, links, people, dates,
 * ids, class names or SQL), and nothing here throws: every part reads empty on an error or a
 * timeout, and the three run in parallel inside one total budget of {@link #TOTAL_BUDGET}.
 */
final class SupportDiagnostics {

  private static final Logger log = LogManager.getLogger(SupportDiagnostics.class);

  /** The whole call, whatever its parts do. */
  static final Duration TOTAL_BUDGET = Duration.ofSeconds(6);
  /** One outbound HTTP call. */
  static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);

  static final String FIELD_ROADMAP = "roadmap";
  static final String FIELD_ISSUES = "issues";
  static final String FIELD_KNOWN_ERRORS = "knownErrors";
  static final String FIELD_SERVER_LOG = "serverLog";

  private SupportDiagnostics() {
  }

  // --- Seams (tests replace them; nothing touches the network or the settings of the machine) ---

  /** An HTTP answer ({@code status = -1} when the call itself failed). */
  static final class Reply {
    final int status;
    final String body;

    Reply(int status, String body) {
      this.status = status;
      this.body = body == null ? "" : body;
    }

    boolean ok() {
      return status >= 200 && status < 300;
    }
  }

  /** One outbound HTTP call (GitHub, Datadog). */
  @FunctionalInterface
  interface Http {
    /**
     * Makes the call and returns its answer; never throws (a failed call is a {@link Reply} with
     * status -1).
     *
     * @param method the HTTP method
     * @param url the full URL
     * @param headers the request headers
     * @param body the request body, or null for none
     * @param timeout the limit for the whole call
     * @return the status and the body
     */
    Reply exec(String method, String url, Map<String, String> headers, String body, Duration timeout);
  }

  private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(4))
      .build();

  static Http http = SupportDiagnostics::realCall;
  static Supplier<SupportDiagnosticsConfig> configSource = SupportDiagnosticsConfig::fromRuntime;
  /** Swappable so a test can check the timeout without waiting six seconds. */
  static Duration totalBudget = TOTAL_BUDGET;

  /** Most threads the three parts and their own sub-calls can use at once, for the whole server. */
  static final int POOL_MAX_THREADS = 16;
  /** Tasks waiting for a thread; past that, a task is refused and its part reads empty. */
  static final int POOL_QUEUE = 32;

  /**
   * Bounded: a burst of requests (or a slow GitHub/Datadog) must not grow threads without limit. A
   * task that finds no thread and no room in the queue is refused ({@link #submit}) and its part
   * reads empty, as on a timeout. Daemon threads, so they never hold the JVM.
   */
  static final AtomicReference<ExecutorService> pool = new AtomicReference<>(newPool());

  /**
   * A new pool with the production bounds. Package-private: a test that saturates the pool swaps in
   * its own through {@link #pool}, so it never competes with the other tests for the shared threads.
   */
  static ThreadPoolExecutor newPool() {
    ThreadPoolExecutor created = new ThreadPoolExecutor(POOL_MAX_THREADS, POOL_MAX_THREADS, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(POOL_QUEUE), r -> {
          Thread t = new Thread(r, "support-diagnostics");
          t.setDaemon(true);
          return t;
        });
    created.allowCoreThreadTimeOut(true);
    return created;
  }

  // --- Rate limit per user ---

  /** Calls of {@code /diagnostics} one user may make per {@link #RATE_WINDOW}. */
  static final int RATE_LIMIT = 10;
  static final Duration RATE_WINDOW = Duration.ofMinutes(1);
  private static final Map<String, Calls> CALLS = new ConcurrentHashMap<>();
  /** Clock of the limiter in milliseconds; swappable for tests. */
  static LongSupplier clockMs = System::currentTimeMillis;

  /**
   * Counts one call of the user and says whether it is allowed: at most {@link #RATE_LIMIT} per
   * {@link #RATE_WINDOW}, in memory (per server, reset on a restart). Each call spends GitHub and
   * Datadog quota, so a script or a loop must not be able to burn it.
   */
  static boolean allowCall(String userId) {
    return allowCall(CALLS, RATE_LIMIT, userId);
  }

  /**
   * The same sliding window over a budget of its own: at most {@code limit} calls of the user per
   * {@link #RATE_WINDOW}, counted in {@code bucket} (a concurrent map the caller owns and clears).
   */
  static boolean allowCall(Map<String, Calls> bucket, int limit, String userId) {
    long now = clockMs.getAsLong();
    long from = now - RATE_WINDOW.toMillis();
    if (bucket.size() > 10_000) {
      bucket.values().removeIf(c -> c.idleSince(from));
    }
    return bucket.computeIfAbsent(userId == null ? "" : userId, k -> new Calls()).tryAdd(now, from, limit);
  }

  /** The instants of one user's recent calls; every access is under the lock of the instance. */
  static final class Calls {
    private final Deque<Long> times = new ArrayDeque<>();

    synchronized boolean idleSince(long from) {
      return times.isEmpty() || times.peekLast() <= from;
    }

    synchronized boolean tryAdd(long now, long from, int limit) {
      while (!times.isEmpty() && times.peekFirst() <= from) {
        times.pollFirst();
      }
      if (times.size() >= limit) {
        return false;
      }
      times.addLast(now);
      return true;
    }
  }

  /** Forgets every counted call (tests). */
  static void resetRateLimit() {
    CALLS.clear();
  }

  private static Reply realCall(String method, String url, Map<String, String> headers, String body,
      Duration timeout) {
    try {
      HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create(url)).timeout(timeout);
      headers.forEach(b::header);
      if (body == null) {
        b.method(method, HttpRequest.BodyPublishers.noBody());
      } else {
        b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
      }
      HttpResponse<String> resp = HTTP_CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
      return new Reply(resp.statusCode(), resp.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Reply(-1, "");
    } catch (Exception e) {
      log.warn("Diagnostics {} call failed: {}", method, e.getMessage());
      return new Reply(-1, "");
    }
  }

  // --- The call ---

  /**
   * Runs a task of the shared pool; the caller waits on the future with its own deadline. When the pool
   * is full the task is not run and the future fails at once, so {@link #await} gives the empty value.
   */
  static <T> Future<T> submit(Callable<T> task) {
    try {
      return pool.get().submit(task);
    } catch (RejectedExecutionException e) {
      log.warn("Diagnostics pool is full: a part is skipped");
      CompletableFuture<T> refused = new CompletableFuture<>();
      refused.completeExceptionally(e);
      return refused;
    }
  }

  /** The value of a part within the deadline, or {@code empty} on a timeout, an interruption or an error. */
  static <T> T await(Future<T> part, long deadlineNanos, T empty, String name) {
    try {
      long left = Math.max(0, deadlineNanos - System.nanoTime());
      T value = part.get(left, TimeUnit.NANOSECONDS);
      return value == null ? empty : value;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      part.cancel(true);
      return empty;
    } catch (Exception e) {
      part.cancel(true);
      log.info("Diagnostics part '{}' gave nothing: {}", name, e.toString());
      return empty;
    }
  }

  /**
   * The diagnostics of one question.
   *
   * @param question the user's last message (only its content words ever leave the core)
   * @param context the app context, already sanitized by {@link SupportAppContext#sanitize}; may be empty
   * @param environment the host name the request came in on (the Datadog part only runs for the
   *     environments configured in {@code support.datadog.logs.environments})
   * @return {@code {roadmap, issues, knownErrors}} (always present, possibly empty) and
   *     {@code serverLog} only when there is something to say; never {@code null}
   */
  static JSONObject run(String question, JSONObject context, String environment) {
    return run(question, context, environment, true);
  }

  /**
   * Like {@link #run(String, JSONObject, String)}; with {@code includeGithub} false the roadmap and the open
   * issues are not looked up (they read empty): the Copilot that has the {@code check_roadmap} tool asks for
   * them itself, and the per-turn lookup would only spend GitHub quota.
   */
  static JSONObject run(String question, JSONObject context, String environment, boolean includeGithub) {
    JSONObject out = new JSONObject();
    JSONArray roadmap = new JSONArray();
    JSONArray issues = new JSONArray();
    JSONArray knownErrors = new JSONArray();
    String serverLog = "";
    try {
      long deadline = System.nanoTime() + totalBudget.toNanos();
      SupportDiagnosticsConfig config = configSource.get();
      Future<JSONArray> roadmapPart = includeGithub
          ? submit(() -> SupportGithubInsights.roadmap(question, config)) : null;
      Future<JSONArray> issuesPart = includeGithub
          ? submit(() -> SupportGithubInsights.issues(question, config)) : null;
      Future<String> logPart = submit(() -> SupportBackendLogs.summary(context, environment, config));
      // Local and instant: no need for a thread.
      knownErrors = SupportKnownErrors.render(SupportKnownErrors.find(context));
      if (includeGithub) {
        roadmap = await(roadmapPart, deadline, roadmap, FIELD_ROADMAP);
        issues = await(issuesPart, deadline, issues, FIELD_ISSUES);
      }
      serverLog = await(logPart, deadline, "", FIELD_SERVER_LOG);
      out.put(FIELD_ROADMAP, roadmap);
      out.put(FIELD_ISSUES, issues);
      out.put(FIELD_KNOWN_ERRORS, knownErrors);
      if (!serverLog.isEmpty()) {
        out.put(FIELD_SERVER_LOG, serverLog);
      }
      return out;
    } catch (JSONException | RuntimeException e) {
      log.warn("Diagnostics failed, answering with what there is: {}", e.toString());
      return safeEmpty();
    }
  }

  private static JSONObject safeEmpty() {
    JSONObject out = new JSONObject();
    try {
      out.put(FIELD_ROADMAP, new JSONArray());
      out.put(FIELD_ISSUES, new JSONArray());
      out.put(FIELD_KNOWN_ERRORS, new JSONArray());
    } catch (JSONException e) {
      // Cannot happen with string keys.
    }
    return out;
  }
}
