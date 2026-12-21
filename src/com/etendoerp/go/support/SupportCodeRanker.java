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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Local re-ranking of the files GitHub's code search returns (flag {@code support-code-search}). GitHub orders by
 * its own relevance, which puts plans, docs, tests and generated files above the source that decides a behaviour;
 * here every candidate is scored by how many DISTINCT query terms appear in its path and in its matching fragments
 * (the path weighs more), source files are boosted, and tests, markdown and plans, lockfiles, generated or built
 * files and translation bundles are demoted. The same path found in several repositories counts once.
 */
final class SupportCodeRanker {

  /** A file GitHub returned: where, and the fragments of it that matched, in GitHub's order. */
  static final class Candidate {
    final String repo;
    final String path;
    final List<String> fragments;
    /** Position in GitHub's own order across the searches, for ties. */
    final int order;
    double score;

    Candidate(String repo, String path, List<String> fragments, int order) {
      this.repo = repo;
      this.path = path;
      this.fragments = fragments;
      this.order = order;
    }
  }

  /*
   * The path classifiers below scan the path's segments and suffixes instead of one big alternation regex: linear,
   * no backtracking, and each remaining pattern is small enough to read at a glance. All comparisons are case
   * insensitive, as the regexes they replace were.
   */
  private static final Set<String> TEST_DIRS = Set.of(
      "test", "tests", "__tests__", "src-test", "e2e", "mcp-tests", "fixture", "fixtures", "mock", "mocks", "testdata",
      "cypress");
  private static final Pattern TEST_FILE = Pattern.compile("\\.(test|spec)\\.[a-z]+$|tests?\\.java$",
      Pattern.CASE_INSENSITIVE);
  private static final List<String> DOC_EXTENSIONS = List.of(".md", ".mdx", ".txt", ".rst", ".adoc");
  private static final Set<String> DOC_DIRS = Set.of(
      "doc", "docs", "plan", "plans", "pending", "artifacts", "agent-prompts", ".claude", ".agents", ".omp", "proposal",
      "proposals");
  private static final List<String> DOC_FILE_PREFIXES = List.of("feedback", "proposal", "readme", "changelog");
  private static final Set<String> GENERATED_DIRS = Set.of("dist", "build", "node_modules", "coverage", ".next", "out");
  private static final Set<String> LOCKFILES = Set.of(
      "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "composer.lock", "gradle.lockfile");
  private static final List<String> GENERATED_EXTENSIONS = List.of(".min.js", ".map", ".snap", ".lock");
  private static final Set<String> I18N_DIRS = Set.of(
      "i18n", "locale", "locales", "translation", "translations", "lang", "languages");
  private static final Pattern I18N_FILE = Pattern.compile("_[a-z]{2}_[a-z]{2}\\.(xml|properties)$",
      Pattern.CASE_INSENSITIVE);
  private static final Pattern MESSAGES_FILE = Pattern.compile("messages?[._-][a-z]{2}(_[a-z]{2})?\\.(json|js)",
      Pattern.CASE_INSENSITIVE);
  private static final List<String> MODEL_XML_DIRS = List.of("src-db/database/model/", "src-db/database/sourcedata/");
  private static final Pattern SOURCE_EXT = Pattern.compile("(?i)\\.(java|js|jsx|mjs|ts|tsx|sql|py|kt|groovy|xsql)$");

  /** Weight of GitHub's own order next to the local score (a term in a path is worth 3, in a fragment 2). */
  static final double ORDER_PRIOR = 8;
  static final double ORDER_SPREAD = 15;

  private SupportCodeRanker() {
  }

  /** Substring test of any alias of the term in the (already lower case) text. */
  private static boolean has(SupportCodeTerms.Term term, String lowerText) {
    for (String alias : term.aliases) {
      if (lowerText.contains(alias)) {
        return true;
      }
    }
    return false;
  }

  /** The share (0..1, weighted) of the terms present in the path or in any fragment of the candidate. */
  static double coverage(Candidate c, List<SupportCodeTerms.Term> terms) {
    String path = c.path.toLowerCase(Locale.ROOT);
    String text = String.join("\n", c.fragments).toLowerCase(Locale.ROOT);
    double all = 0;
    double present = 0;
    for (SupportCodeTerms.Term t : terms) {
      all += t.weight;
      if (has(t, path) || has(t, text)) {
        present += t.weight;
      }
    }
    return all == 0 ? 0 : present / all;
  }

  /** The lower case directory names of the path, and the file name as its last element. */
  private static String[] segments(String path) {
    return path.toLowerCase(Locale.ROOT).split("/", -1);
  }

  private static boolean anyDir(String[] segments, Set<String> dirs) {
    for (String segment : segments) {
      if (dirs.contains(segment)) {
        return true;
      }
    }
    return false;
  }

  private static boolean endsWithAny(String text, List<String> suffixes) {
    for (String suffix : suffixes) {
      if (text.endsWith(suffix)) {
        return true;
      }
    }
    return false;
  }

  static boolean isTest(String path) {
    return anyDir(segments(path), TEST_DIRS) || TEST_FILE.matcher(path).find();
  }

  static boolean isDoc(String path) {
    String[] segments = segments(path);
    String file = segments[segments.length - 1];
    if (endsWithAny(path.toLowerCase(Locale.ROOT), DOC_EXTENSIONS) || anyDir(segments, DOC_DIRS)) {
      return true;
    }
    for (String prefix : DOC_FILE_PREFIXES) {
      if (file.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  static boolean isGenerated(String path) {
    String[] segments = segments(path);
    return anyDir(segments, GENERATED_DIRS) || LOCKFILES.contains(segments[segments.length - 1])
        || endsWithAny(path.toLowerCase(Locale.ROOT), GENERATED_EXTENSIONS);
  }

  static boolean isI18n(String path) {
    String[] segments = segments(path);
    String lower = path.toLowerCase(Locale.ROOT);
    return anyDir(segments, I18N_DIRS) || I18N_FILE.matcher(path).find() || lower.endsWith(".po")
        || MESSAGES_FILE.matcher(segments[segments.length - 1]).matches();
  }

  /** The database model and source data XML, and the {@code .xsql} files. */
  static boolean isModelXml(String path) {
    String lower = path.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".xsql")) {
      return true;
    }
    if (!lower.endsWith(".xml")) {
      return false;
    }
    for (String dir : MODEL_XML_DIRS) {
      int at = lower.indexOf(dir);
      while (at >= 0) {
        // at the start of the path or of a directory, and at least one character before ".xml"
        if ((at == 0 || lower.charAt(at - 1) == '/') && lower.length() - (at + dir.length()) > ".xml".length()) {
          return true;
        }
        at = lower.indexOf(dir, at + 1);
      }
    }
    return false;
  }

  /** Multiplier for the kind of file: more than 1 for source, much less for what only talks about the code. */
  static double kind(String path, boolean aboutMessages) {
    if (isGenerated(path)) {
      return 0.05;
    }
    if (isTest(path)) {
      return 0.35;
    }
    if (isDoc(path)) {
      return 0.3;
    }
    if (isI18n(path)) {
      return aboutMessages ? 0.8 : 0.3;
    }
    if (SOURCE_EXT.matcher(path).find() || isModelXml(path)) {
      return 1.4;
    }
    return 0.8;
  }

  /** The area hint as the path words it boosts (soft: a boost, never a filter). */
  static List<String> areaWords(String area) {
    if (area == null) {
      return List.of();
    }
    switch (area.toLowerCase(Locale.ROOT)) {
      case "invoice":
        return List.of("invoice", "docno", "documentno");
      case "payment":
        return List.of("payment", "finaccount", "fin_", "financial", "paymentterm");
      case "bank":
        return List.of("bank", "statement", "finaccount", "financial");
      case "product":
        return List.of("product");
      case "tax":
        return List.of("tax");
      case "accounting":
        return List.of("acct", "accounting", "period", "posting", "fact");
      default:
        return List.of();
    }
  }

  private static final Set<String> MESSAGE_ALIASES = Set.of("message", "msg", "translation", "label");

  /** True when the query is about messages or translations, which makes the translation bundles relevant. */
  private static boolean aboutMessages(List<SupportCodeTerms.Term> terms) {
    for (SupportCodeTerms.Term t : terms) {
      for (String alias : t.aliases) {
        if (MESSAGE_ALIASES.contains(alias)) {
          return true;
        }
      }
    }
    return false;
  }

  /** The multiplier of the area hint: a path with any of the words gets a boost, once. */
  private static double areaBoost(String lowerPath, List<String> areaWords) {
    for (String w : areaWords) {
      if (lowerPath.contains(w)) {
        return 1.25;
      }
    }
    return 1.0;
  }

  private static double score(Candidate c, List<SupportCodeTerms.Term> terms, List<String> areaWords,
      boolean aboutMessages) {
    String path = c.path.toLowerCase(Locale.ROOT);
    String text = String.join("\n", c.fragments).toLowerCase(Locale.ROOT);
    double base = 0;
    for (SupportCodeTerms.Term t : terms) {
      base += t.weight * ((has(t, path) ? 3.0 : 0) + (has(t, text) ? 2.0 : 0));
    }
    double mult = kind(c.path, aboutMessages) * (0.4 + 0.6 * coverage(c, terms)) * areaBoost(path, areaWords);
    // GitHub's own relevance order is a fair prior: the first files it names keep an edge over a later one with the same words.
    return (base + ORDER_PRIOR / (1.0 + c.order / ORDER_SPREAD)) * mult;
  }

  /** Scores, dedupes by path (best wins) and orders the candidates; best first. */
  static List<Candidate> rank(List<Candidate> candidates, List<SupportCodeTerms.Term> terms, String area) {
    boolean aboutMessages = aboutMessages(terms);
    List<String> areaWords = areaWords(area);
    Map<String, Candidate> best = new LinkedHashMap<>();
    for (Candidate c : candidates) {
      c.score = score(c, terms, areaWords, aboutMessages);
      Candidate previous = best.get(c.path);
      if (previous == null || c.score > previous.score) {
        best.put(c.path, c);
      }
    }
    List<Candidate> out = new ArrayList<>(best.values());
    out.sort(Comparator.<Candidate>comparingDouble(c -> -c.score).thenComparingInt(c -> c.order));
    return out;
  }

  /** The fragment of the candidate that holds the most terms (the first one on a tie); empty when there is none. */
  private static String richestFragment(Candidate c, List<SupportCodeTerms.Term> terms) {
    String best = "";
    int bestHits = -1;
    for (String f : c.fragments) {
      int hits = f == null || f.isBlank() ? -1 : termHits(f.toLowerCase(Locale.ROOT), terms);
      if (hits > bestHits) {
        best = f;
        bestHits = hits;
      }
    }
    return best;
  }

  private static int termHits(String lower, List<SupportCodeTerms.Term> terms) {
    int hits = 0;
    for (SupportCodeTerms.Term t : terms) {
      if (has(t, lower)) {
        hits++;
      }
    }
    return hits;
  }

  /** The earliest position of any alias of any term in the (lower case) text, or -1. */
  private static int firstTermAt(String lower, List<SupportCodeTerms.Term> terms) {
    int at = -1;
    for (SupportCodeTerms.Term t : terms) {
      for (String alias : t.aliases) {
        int i = lower.indexOf(alias);
        if (i >= 0 && (at < 0 || i < at)) {
          at = i;
        }
      }
    }
    return at;
  }

  /**
   * The fragment of the candidate with the most terms, cut to about {@code limit} characters around the first term
   * in it (not yet masked); empty when GitHub sent none.
   */
  static String bestFragment(Candidate c, List<SupportCodeTerms.Term> terms, int limit) {
    String best = richestFragment(c, terms);
    if (best.length() <= limit) {
      return best;
    }
    int at = firstTermAt(best.toLowerCase(Locale.ROOT), terms);
    int start = Math.max(0, Math.min(best.length() - limit, (at < 0 ? 0 : at) - limit / 3));
    return best.substring(start, Math.min(best.length(), start + limit));
  }
}
