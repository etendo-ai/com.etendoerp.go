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

  private static final Pattern TEST_PATH = Pattern.compile(
      "(?i)(^|/)(tests?|__tests__|src-test|e2e|mcp-tests|fixtures?|mocks?|testdata|cypress)(/|$)|\\.(test|spec)\\.[a-z]+$|Tests?\\.java$");
  private static final Pattern DOC_PATH = Pattern.compile(
      "(?i)\\.(md|mdx|txt|rst|adoc)$|(^|/)(docs?|plans?|pending|artifacts|agent-prompts|\\.claude|\\.agents|\\.omp|proposals?)(/|$)"
          + "|(^|/)(feedback|proposal|readme|changelog)[^/]*$");
  private static final Pattern GENERATED_PATH = Pattern.compile(
      "(?i)(^|/)(dist|build|node_modules|coverage|\\.next|out)(/|$)|(^|/)(package-lock\\.json|yarn\\.lock|pnpm-lock\\.yaml|"
          + "composer\\.lock|gradle\\.lockfile)$|\\.(min\\.js|map|snap|lock)$");
  private static final Pattern I18N_PATH = Pattern.compile(
      "(?i)(^|/)(i18n|locales?|translations?|lang|languages)(/|$)|_[a-z]{2}_[A-Z]{2}\\.(xml|properties)$|\\.po$|(^|/)messages?[._-][a-z]{2}(_[a-z]{2})?\\.(json|js)$");
  private static final Pattern SOURCE_EXT = Pattern.compile("(?i)\\.(java|js|jsx|mjs|ts|tsx|sql|py|kt|groovy|xsql)$");
  private static final Pattern MODEL_XML = Pattern.compile("(?i)(^|/)src-db/database/(model|sourcedata)/.+\\.xml$|\\.xsql$");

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

  /** Multiplier for the kind of file: more than 1 for source, much less for what only talks about the code. */
  static double kind(String path, boolean aboutMessages) {
    if (GENERATED_PATH.matcher(path).find()) {
      return 0.05;
    }
    if (TEST_PATH.matcher(path).find()) {
      return 0.35;
    }
    if (DOC_PATH.matcher(path).find()) {
      return 0.3;
    }
    if (I18N_PATH.matcher(path).find()) {
      return aboutMessages ? 0.8 : 0.3;
    }
    if (SOURCE_EXT.matcher(path).find() || MODEL_XML.matcher(path).find()) {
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

  /** Scores, dedupes by path (best wins) and orders the candidates; best first. */
  static List<Candidate> rank(List<Candidate> candidates, List<SupportCodeTerms.Term> terms, String area) {
    boolean aboutMessages = false;
    for (SupportCodeTerms.Term t : terms) {
      for (String alias : t.aliases) {
        if (alias.equals("message") || alias.equals("msg") || alias.equals("translation") || alias.equals("label")) {
          aboutMessages = true;
        }
      }
    }
    List<String> areaWords = areaWords(area);
    Map<String, Candidate> best = new LinkedHashMap<>();
    for (Candidate c : candidates) {
      String path = c.path.toLowerCase(Locale.ROOT);
      String text = String.join("\n", c.fragments).toLowerCase(Locale.ROOT);
      double base = 0;
      for (SupportCodeTerms.Term t : terms) {
        base += t.weight * ((has(t, path) ? 3.0 : 0) + (has(t, text) ? 2.0 : 0));
      }
      double mult = kind(c.path, aboutMessages) * (0.4 + 0.6 * coverage(c, terms));
      for (String w : areaWords) {
        if (path.contains(w)) {
          mult *= 1.25;
          break;
        }
      }
      // GitHub's own relevance order is a fair prior: the first files it names keep an edge over a later one with the same words.
      c.score = (base + ORDER_PRIOR / (1.0 + c.order / ORDER_SPREAD)) * mult;
      Candidate previous = best.get(c.path);
      if (previous == null || c.score > previous.score) {
        best.put(c.path, c);
      }
    }
    List<Candidate> out = new ArrayList<>(best.values());
    out.sort(Comparator.<Candidate>comparingDouble(c -> -c.score).thenComparingInt(c -> c.order));
    return out;
  }

  /**
   * The fragment of the candidate with the most terms, cut to about {@code limit} characters around the first term
   * in it (not yet masked); empty when GitHub sent none.
   */
  static String bestFragment(Candidate c, List<SupportCodeTerms.Term> terms, int limit) {
    String best = "";
    int bestHits = -1;
    for (String f : c.fragments) {
      if (f == null || f.isBlank()) {
        continue;
      }
      String lower = f.toLowerCase(Locale.ROOT);
      int hits = 0;
      for (SupportCodeTerms.Term t : terms) {
        if (has(t, lower)) {
          hits++;
        }
      }
      if (hits > bestHits) {
        best = f;
        bestHits = hits;
      }
    }
    if (best.length() <= limit) {
      return best;
    }
    String lower = best.toLowerCase(Locale.ROOT);
    int at = -1;
    for (SupportCodeTerms.Term t : terms) {
      for (String alias : t.aliases) {
        int i = lower.indexOf(alias);
        if (i >= 0 && (at < 0 || i < at)) {
          at = i;
        }
      }
    }
    int start = Math.max(0, Math.min(best.length() - limit, (at < 0 ? 0 : at) - limit / 3));
    return best.substring(start, Math.min(best.length(), start + limit));
  }
}
