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
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.Test;

/**
 * Source-reading guard: a DAL event observer must not flush the session (ETP-6634).
 *
 * <p><b>The bug this guards.</b> Observers ({@code @Observes EntityNewEvent / EntityUpdateEvent /
 * EntityDeleteEvent}) run while Hibernate is flushing. A flush started from there, directly with
 * {@code OBDal.flush()} or through {@code OBDal.getConnection()} (which flushes before returning
 * the connection), dirty-checks the same entity again and fires the same observer again. A refusal
 * worded through {@code OBDal.getConnection()} recursed this way until the thread ran out of
 * stack, sometimes inside the JDBC driver, and the broken pooled connection then failed every
 * request of the server until restart.
 *
 * <p><b>The rule.</b>
 * <ol>
 *   <li>No method reachable from an observer method of the same class may call {@code flush()} or
 *       {@code getConnection()} with no argument. Use {@code getConnection(false)}, or a query with
 *       {@code FlushMode.MANUAL}. The reach is followed through the class's own methods; a flush in
 *       a method no observer reaches (such as {@code NeoTenantWriteGuard.call}) is not flagged. In
 *       an abstract observer base, every method counts as reached.</li>
 *   <li>The shared refusal builders observers call ({@link #REFUSAL_BUILDERS}) never make those
 *       calls at all, since any observer may reach them.</li>
 * </ol>
 * shortcut: calls into other classes (a helper an observer delegates to) are not followed, except
 * the refusal builders pinned by rule 2; extend {@link #REFUSAL_BUILDERS} when a new shared helper
 * starts being called from observers.
 * The check is textual, like {@code NeoHandlerUpdatedFieldGuardTest}; the scanner tests at the end
 * prove it flags a violation and leaves the legitimate shapes alone.
 *
 * @covers com.etendoerp.go.schemaforge.NeoMessageText
 * @covers com.etendoerp.go.schemaforge.MessageKeyedException
 */
public class ObserverFlushGuardTest {

  private static final String SOURCE_ROOT = "src/com/etendoerp/go";
  /** Builders of refusals any observer may call: never a flushing call, anywhere in the file. */
  private static final List<String> REFUSAL_BUILDERS = List.of(
      "schemaforge/NeoMessageText.java", "schemaforge/MessageKeyedException.java",
      "schemaforge/NeoRefusalException.java", "schemaforge/NeoHints.java");

  /** Calls that flush the session before answering: no-argument forms only. */
  private static final Pattern FLUSHING_CALL = Pattern.compile(
      "\\.(?:flush|getConnection)\\s*\\(\\s*\\)|\\bDalConnectionProvider\\s*\\(\\s*\\)");
  /** An observer parameter, also when other annotations (with arguments) sit beside it. */
  private static final Pattern OBSERVER_PARAMETER = Pattern.compile(
      "@Observes\\b[^,]*?\\bEntity(?:New|Update|Delete)Event\\b");
  /** What follows a method's parameter list: an optional throws clause, then its body. */
  private static final Pattern HEADER_TAIL = Pattern.compile("\\s*(?:throws[\\w.,\\s]+)?\\{");
  private static final Pattern ABSTRACT_OBSERVER = Pattern.compile(
      "abstract\\s+class\\s+\\w+(?:<[^{]*?>)?\\s+extends\\s+EntityPersistenceEventObserver\\b");
  private static final Pattern CALL = Pattern.compile("\\b(\\w+)\\s*\\(");
  private static final Set<String> KEYWORDS = Set.of(
      "if", "for", "while", "switch", "catch", "synchronized", "try", "return", "new");

  // ── the guards ─────────────────────────────────────────────────────────

  @Test
  public void noObserverPathFlushesTheSession() throws IOException {
    List<String> violations = new ArrayList<>();
    for (Path file : javaFiles()) {
      for (String violation : observerViolations(read(file))) {
        violations.add(sourceRoot().relativize(file) + ": " + violation);
      }
    }
    assertEquals("DAL observers must not flush (take getConnection(false)): "
        + violations, List.of(), violations);
  }

  @Test
  public void noRefusalBuilderFlushesTheSession() throws IOException {
    for (String builder : REFUSAL_BUILDERS) {
      Path file = sourceRoot().resolve(builder);
      assertTrue("refusal builder not found: " + file, Files.isRegularFile(file));
      assertFalse(builder + " must not make a flushing call: observers reach it",
          FLUSHING_CALL.matcher(read(file)).find());
    }
  }

  // ── the scanner proves what it catches ─────────────────────────────────

  @Test
  public void aFlushReachedThroughAHelperIsFlagged() {
    String source = "class A {\n"
        + "  public void onUpdate(@Observes EntityUpdateEvent event) { check(event); }\n"
        + "  private void check(Object e) { String t = word(\"k\"); }\n"
        + "  private static String word(String k) {\n"
        + "    Connection c = OBDal.getInstance().getConnection();\n    return k;\n  }\n}";

    assertEquals(List.of("word: .getConnection()"), observerViolations(scrub(source)));
  }

  @Test
  public void aFlushOutsideTheObserverPathIsNotFlagged() {
    String source = "class Guard {\n"
        + "  public static <T> T call(Callable<T> body) throws Exception {\n"
        + "    T r = body.call(); OBDal.getInstance().flush(); return r;\n  }\n"
        + "  public void onSave(@Observes EntityNewEvent event) { check(event); }\n"
        + "  private void check(Object e) { if (e == null) { return; } }\n}";

    assertEquals(List.of(), observerViolations(scrub(source)));
  }

  @Test
  public void aFlushInAnAbstractObserverBaseIsFlagged() {
    String source = "public abstract class Base<A extends BaseOBObject>\n"
        + "    extends EntityPersistenceEventObserver {\n"
        + "  protected void purge(A access) { OBDal.getInstance().flush(); }\n}";

    assertEquals(List.of("purge: .flush()"), observerViolations(scrub(source)));
  }

  @Test
  public void anObserverWithAnnotatedParameterIsScanned() {
    String source = "class C {\n"
        + "  public void onDelete(@Observes @Priority(RUN_FIRST) EntityDeleteEvent event) {\n"
        + "    ConnectionProvider cp = new org.openbravo.service.db.DalConnectionProvider();\n"
        + "  }\n}";

    assertEquals(List.of("onDelete: DalConnectionProvider()"),
        observerViolations(scrub(source)));
  }

  @Test
  public void aDalConnectionProviderWithoutFlushIsNotFlagged() {
    String source = "class D {\n"
        + "  public void onSave(@Observes EntityNewEvent event) {\n"
        + "    ConnectionProvider cp = new DalConnectionProvider(false);\n  }\n}";

    assertEquals(List.of(), observerViolations(scrub(source)));
  }

  @Test
  public void longLiteralsAndTextBlocksAreScrubbedWithoutDeepRecursion() {
    String longText = "x\\\"y".repeat(50_000);
    String source = "class E {\n  String a = \"" + longText + "\";\n"
        + "  String b = \"\"\"\n    \\\"\"\" OBDal.getInstance().flush();\n    \"\"\";\n"
        + "  void f() { g(); }\n}";

    String scrubbed = scrub(source);

    assertFalse(scrubbed.contains("flush"));
    assertTrue(scrubbed.contains("void f() { g(); }"));
  }

  @Test
  public void aConnectionTakenWithoutFlushIsNotFlagged() {
    String source = "class B {\n"
        + "  public void onDelete(@Observes EntityDeleteEvent event) {\n"
        + "    Connection c = OBDal.getInstance().getConnection(false);\n"
        + "    String s = \"OBDal.getInstance().flush()\";\n  }\n}";

    assertEquals(List.of(), observerViolations(scrub(source)));
  }

  // ── scanner ────────────────────────────────────────────────────────────

  /** {@code method: call} for each flushing call reachable from an observer method of the class. */
  static List<String> observerViolations(String source) {
    Map<String, List<String>> methods = methodBodies(source);
    List<String> violations = new ArrayList<>();
    for (String method : reachableFromObservers(source, methods)) {
      for (String body : methods.get(method)) {
        Matcher call = FLUSHING_CALL.matcher(body);
        while (call.find()) {
          violations.add(method + ": " + call.group().replaceAll("\\s+", " "));
        }
      }
    }
    return violations;
  }

  /** A method header: its name, its parameter text and the index of its body's opening brace. */
  private record Header(String name, String parameters, int bodyOpen) {
  }

  /**
   * Every method header in the source: a name, its parameter list, an optional throws clause and
   * the opening brace of the body. The parameter list is closed by
   * counting parentheses, so annotations with arguments ({@code @Priority(1)}) stay inside it.
   */
  private static List<Header> headers(String source) {
    List<Header> headers = new ArrayList<>();
    Matcher start = CALL.matcher(source);
    Matcher tail = HEADER_TAIL.matcher(source);
    while (start.find()) {
      int close = matching(source, start.end() - 1, '(', ')');
      if (close > 0 && tail.region(close + 1, source.length()).lookingAt()) {
        headers.add(new Header(start.group(1), source.substring(start.end(), close),
            tail.end() - 1));
      }
    }
    return headers;
  }

  /** Method name to the bodies declared with it (overloads share a name). */
  private static Map<String, List<String>> methodBodies(String source) {
    Map<String, List<String>> methods = new HashMap<>();
    for (Header header : headers(source)) {
      if (!KEYWORDS.contains(header.name())) {
        int close = matching(source, header.bodyOpen(), '{', '}');
        String body = close > 0 ? source.substring(header.bodyOpen(), close + 1)
            : source.substring(header.bodyOpen());
        methods.computeIfAbsent(header.name(), k -> new ArrayList<>()).add(body);
      }
    }
    return methods;
  }

  /** Index of the bracket closing the one at {@code open}, or -1 when it is never closed. */
  private static int matching(String source, int open, char opening, char closing) {
    int depth = 0;
    for (int i = open; i < source.length(); i++) {
      char c = source.charAt(i);
      if (c == opening) {
        depth++;
      } else if (c == closing && --depth == 0) {
        return i;
      }
    }
    return -1;
  }

  /** The observer methods and every method of the class they reach, in call order. */
  private static Set<String> reachableFromObservers(String source,
      Map<String, List<String>> methods) {
    Deque<String> pending = new ArrayDeque<>(observerMethods(source));
    Set<String> reached = new HashSet<>();
    while (!pending.isEmpty()) {
      String method = pending.pop();
      if (methods.containsKey(method) && reached.add(method)) {
        methods.get(method).forEach(body -> pending.addAll(calledNames(body)));
      }
    }
    return reached;
  }

  /**
   * The observer methods of the class. In an abstract observer base every method counts: its
   * subclasses' observers call into it, and the scan does not follow calls across files.
   */
  private static List<String> observerMethods(String source) {
    boolean abstractBase = ABSTRACT_OBSERVER.matcher(source).find();
    List<String> observers = new ArrayList<>();
    for (Header header : headers(source)) {
      if (abstractBase || OBSERVER_PARAMETER.matcher(header.parameters()).find()) {
        observers.add(header.name());
      }
    }
    return observers;
  }

  private static List<String> calledNames(String body) {
    List<String> names = new ArrayList<>();
    Matcher call = CALL.matcher(body);
    while (call.find()) {
      names.add(call.group(1));
    }
    return names;
  }

  // ── files ──────────────────────────────────────────────────────────────

  /**
   * Comments removed and every text block, string or char literal replaced by {@code ""}, so
   * neither can fake or hide a call. A character scan, not a regex: it cannot recurse on a long
   * literal, and a backslash escape (including {@code \"""} in a text block) never closes one.
   */
  static String scrub(String source) {
    StringBuilder out = new StringBuilder(source.length());
    int i = 0;
    while (i < source.length()) {
      int end = noiseEnd(source, i);
      if (end < 0) {
        out.append(source.charAt(i++));
      } else {
        out.append(source.charAt(i) == '/' ? "" : "\"\"");
        i = end;
      }
    }
    return out.toString();
  }

  /** End (exclusive) of the comment or literal starting at {@code i}, or -1 when none does. */
  private static int noiseEnd(String source, int i) {
    if (source.startsWith("/*", i)) {
      int close = source.indexOf("*/", i + 2);
      return close < 0 ? source.length() : close + 2;
    }
    if (source.startsWith("//", i)) {
      int newline = source.indexOf('\n', i);
      return newline < 0 ? source.length() : newline;
    }
    if (source.startsWith("\"\"\"", i)) {
      return quotedEnd(source, i + 3, "\"\"\"");
    }
    char c = source.charAt(i);
    return c == '"' || c == '\'' ? quotedEnd(source, i + 1, String.valueOf(c)) : -1;
  }

  /** End (exclusive) of a literal whose body starts at {@code from}; escapes are skipped. */
  private static int quotedEnd(String source, int from, String close) {
    int i = from;
    while (i < source.length() && !source.startsWith(close, i)) {
      i += source.charAt(i) == '\\' ? 2 : 1;
    }
    return Math.min(i + close.length(), source.length());
  }

  private static String read(Path file) throws IOException {
    return scrub(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
  }

  /** Resolves the source root whether tests run from the module root or the workspace root. */
  private static Path sourceRoot() {
    Path fromModule = Paths.get(SOURCE_ROOT);
    return Files.isDirectory(fromModule) ? fromModule
        : Paths.get("modules/com.etendoerp.go", SOURCE_ROOT);
  }

  private static List<Path> javaFiles() throws IOException {
    Path root = sourceRoot();
    assertTrue("source root not found: " + root.toAbsolutePath(), Files.isDirectory(root));
    try (Stream<Path> walk = Files.walk(root)) {
      return walk.filter(p -> p.toString().endsWith(".java")).collect(Collectors.toList());
    }
  }
}
