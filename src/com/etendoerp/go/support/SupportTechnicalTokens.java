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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The technical tokens that a roadmap description must not carry (paths, org/repo names, file names, Java package and
 * class names), found by scanning the text by hand: linear, no regex backtracking. Used by
 * {@link SupportRoadmap#describe}.
 */
final class SupportTechnicalTokens {

  private static final Pattern PATH_HINT = Pattern.compile(
      "(?i)(?:^|/)(?:src|src-test|lib|libs|modules|web|build|node_modules)/|\\.[a-z0-9]{1,6}(?:/|$)|[-_.]");

  /** File names: Foo.java, build.gradle, data.csv. */
  private static final Pattern FILE_CANDIDATE = Pattern.compile("\\b[\\w-]+\\.(\\w+)\\b");
  private static final Set<String> FILE_EXTENSIONS = Set.of(
      "java", "js", "jsx", "ts", "tsx", "mjs", "json", "xml", "yml", "yaml", "sql", "py", "md", "html", "css", "gradle",
      "properties", "sh", "txt", "csv");

  private SupportTechnicalTokens() {
  }

  private static boolean isWordChar(char c) {
    return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
  }

  private static boolean isIdentStart(char c) {
    return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_';
  }

  private static boolean isLowerOrDigit(char c) {
    return c >= 'a' && c <= 'z' || c >= '0' && c <= '9';
  }

  /** The index of the first character from {@code from} on that is not a word character. */
  private static int wordEnd(String t, int from) {
    int end = from;
    while (end < t.length() && isWordChar(t.charAt(end))) {
      end++;
    }
    return end;
  }

  /** A character of a path segment: a word character, a dot or a hyphen. */
  private static boolean isPathChar(char c) {
    return isWordChar(c) || c == '.' || c == '-';
  }

  /** The text without its paths and org/repo names that read as technical ({@link #PATH_HINT}); the rest as it was. */
  static String dropPaths(String text) {
    StringBuilder out = new StringBuilder(text.length());
    int copied = 0;
    int i = 0;
    while (i < text.length()) {
      int end = slashTokenEnd(text, i);
      if (end < 0) {
        i = -end;
        continue;
      }
      if (PATH_HINT.matcher(text.substring(i, end)).find()) {
        out.append(text, copied, i).append(' ');
        copied = end;
      }
      i = end;
    }
    return out.append(text, copied, text.length()).toString();
  }

  /**
   * Looks for a slash-joined token starting at {@code at}: not right after a word character or a slash, an optional
   * {@code ./}, {@code ../} or {@code /}, a word ({@code [A-Za-z_][\w.-]*}) and one or more {@code /segment}
   * where a segment is a run of {@code [\w.-]} without its trailing dots and not empty.
   *
   * @return the end of the token when there is one; else the negated position where the search goes on
   */
  private static int slashTokenEnd(String t, int at) {
    int resume = -(at + 1);
    if (at > 0 && (isWordChar(t.charAt(at - 1)) || t.charAt(at - 1) == '/')) {
      return resume;
    }
    int p = slashPrefixEnd(t, at);
    if (p >= t.length() || !isIdentStart(t.charAt(p))) {
      return resume;
    }
    int wordEnd = pathCharsEnd(t, p + 1);
    int end = segmentsEnd(t, wordEnd);
    // A start inside this word reaches the same slash, so it fails the same way: go on from where a ./ or ../ can begin.
    return end < 0 ? -Math.max(at + 1, wordEnd - 2) : end;
  }

  /** Where the optional {@code ../}, {@code ./} or {@code /} that opens a path ends (at {@code at} when there is none). */
  private static int slashPrefixEnd(String t, int at) {
    if (t.startsWith("../", at)) {
      return at + 3;
    }
    if (t.startsWith("./", at)) {
      return at + 2;
    }
    return t.charAt(at) == '/' ? at + 1 : at;
  }

  /** The index of the first character from {@code from} on that is not a path character. */
  private static int pathCharsEnd(String t, int from) {
    int end = from;
    while (end < t.length() && isPathChar(t.charAt(end))) {
      end++;
    }
    return end;
  }

  /** The end of the run of {@code /segment} that starts at {@code slash} (a segment is not empty and does not end in a dot), or -1. */
  private static int segmentsEnd(String t, int slash) {
    int end = -1;
    int pos = slash;
    while (pos < t.length() && t.charAt(pos) == '/') {
      int last = pathCharsEnd(t, pos + 1);
      while (last > pos + 1 && t.charAt(last - 1) == '.') {
        last--;
      }
      if (last == pos + 1) {
        return end;
      }
      end = last;
      pos = last;
    }
    return end;
  }

  /** The text without its file names (Foo.java, build.gradle, data.csv...), each replaced by a space. */
  static String dropFileNames(String text) {
    Matcher m = FILE_CANDIDATE.matcher(text);
    StringBuilder out = new StringBuilder(text.length());
    int copied = 0;
    int from = 0;
    while (from <= text.length() && m.find(from)) {
      if (FILE_EXTENSIONS.contains(m.group(1).toLowerCase(Locale.ROOT))) {
        out.append(text, copied, m.start()).append(' ');
        copied = m.end();
        from = m.end();
      } else {
        // Not a file extension: a name that follows it (a.xyz.json) may still be a file.
        from = m.start(1);
      }
    }
    return out.append(text, copied, text.length()).toString();
  }

  /** The Java regex word boundary, used as such (it is Unicode aware where {@code \\w} is not). */
  private static final Pattern WORD_BOUNDARY = Pattern.compile("\\b");

  private static boolean boundaryAt(Matcher boundary, int index) {
    boundary.region(index, index);
    return boundary.lookingAt();
  }

  /** The text without its Java package / class names (com.etendoerp.go.Foo: a lower case word and two or more dotted names). */
  static String dropPackageNames(String text) {
    Matcher boundary = WORD_BOUNDARY.matcher(text).useTransparentBounds(true).useAnchoringBounds(false);
    StringBuilder out = new StringBuilder(text.length());
    int copied = 0;
    int i = 0;
    int n = text.length();
    while (i < n) {
      int end = packageNameEnd(text, i, boundary);
      if (end > 0) {
        out.append(text, copied, i).append(' ');
        copied = end;
        i = end;
      } else {
        i++;
      }
    }
    return out.append(text, copied, n).toString();
  }

  /**
   * The end of {@code \b[a-z][a-z0-9]*(\.[A-Za-z_]\w*){2,}\b} starting at {@code at}, or -1. With the word boundary
   * after the last name failing (a letter that is not ASCII follows it) one name less is tried, as the regex does.
   */
  private static int packageNameEnd(String t, int at, Matcher boundary) {
    int n = t.length();
    char first = t.charAt(at);
    if (first < 'a' || first > 'z' || !boundaryAt(boundary, at)) {
      return -1;
    }
    int pos = at + 1;
    while (pos < n && isLowerOrDigit(t.charAt(pos))) {
      pos++;
    }
    List<Integer> ends = new ArrayList<>();
    while (pos + 1 < n && t.charAt(pos) == '.' && isIdentStart(t.charAt(pos + 1))) {
      pos = wordEnd(t, pos + 2);
      ends.add(pos);
    }
    for (int names = ends.size(); names >= 2; names--) {
      if (boundaryAt(boundary, ends.get(names - 1))) {
        return ends.get(names - 1);
      }
    }
    return -1;
  }

}
