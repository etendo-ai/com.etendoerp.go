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

package com.etendoerp.go.schemaforge.ocr;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;

/**
 * The typo rule of the product decision (ETP-6364): a short description whose trigram similarity is
 * too low to rank (a transposition such as "Agau" for "Agua" scores 40) is still the catalog product
 * that is ONE edit away. Used by {@link InboxProductDecision} only when nothing reaches the ranking
 * floor, over the search's unfiltered candidates, and never to link: the result is a suggestion the
 * user confirms.
 *
 * <p>A candidate is a typo of the description when, on the accent- and case-normalized texts
 * ({@link OcrProductMatch#normalizeProductName}): the description has at least {@value #MIN_LENGTH}
 * chars ({@value #TRANSPOSITION_MIN_LENGTH} when the one edit is an adjacent transposition, see
 * below); the two differ by exactly one edit (optimal string alignment: an insertion, deletion,
 * substitution or transposition of two adjacent chars counts 1); they carry the same numbers, the same
 * single-letter tokens (sizes such as "m" or "l") and the same count of n-tildes. Exactly one candidate
 * must qualify.
 *
 * <p>Why two minimum lengths: on a short text a substitution, insertion or deletion often yields
 * ANOTHER real word ("agua"/"agus"/"agu"), so any-edit needs {@value #MIN_LENGTH} characters. Swapping
 * two adjacent letters ("agau" for "agua", "auga" for "agua") almost never produces another real
 * word, so a transposition is trusted from {@value #TRANSPOSITION_MIN_LENGTH} characters. Measured on
 * a dictionary simulation: 0.01-0.3 % false suggestions for 4-letter transpositions against 0.4-7.9 %
 * for 5-letter any-edit.</p>
 *
 * <p>Two edits are NOT a typo on purpose ("Zumo de Pera 0,5L" is not "Zumo de Piña 0,5L"):
 * long names are the trigram ranking's business.</p>
 */
final class InboxProductTypo {

  /** Shortest normalized description the rule applies to ("ano" vs "año" is too short to trust). */
  static final int MIN_LENGTH = 5;
  /** Shortest description accepted when the one edit is an adjacent transposition ("agau" for "agua"). */
  static final int TRANSPOSITION_MIN_LENGTH = 4;
  /** Edits allowed, for every length. */
  static final int MAX_DISTANCE = 1;

  private static final Pattern NUMBER = Pattern.compile("\\d+(?:[.,]\\d+)?");
  private static final Pattern TOKEN_SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}]+");

  private InboxProductTypo() {
  }

  /**
   * The one candidate that is a typo of the description.
   *
   * @param description the line description
   * @param candidates  the search's candidates, unfiltered by similarity
   * @return the candidate, empty when none or more than one qualifies
   */
  static Optional<Candidate> uniqueTypo(String description, List<Candidate> candidates) {
    String wanted = OcrProductMatch.normalizeProductName(description);
    if (wanted.length() < TRANSPOSITION_MIN_LENGTH) {
      return Optional.empty();
    }
    List<Candidate> close = candidates.stream().filter(c -> c.id() != null)
        .filter(c -> wanted.length() >= MIN_LENGTH
            || isTransposition(wanted, OcrProductMatch.normalizeProductName(c.name())))
        .filter(c -> isTypoAway(wanted, OcrProductMatch.normalizeProductName(c.name())))
        .collect(Collectors.toList());
    return close.size() == 1 ? Optional.of(close.get(0)) : Optional.empty();
  }

  /**
   * Whether {@code name} is a typo of {@code description} (both normalized): different, within one
   * edit, and with the same n-tildes, numbers and single-letter tokens ("cerveza 0,33l" is not
   * "cerveza 0,5l", "talla m" is not "talla l").
   */
  static boolean isTypoAway(String description, String name) {
    if (name.equals(description)) {
      return false;
    }
    if (Math.abs(description.length() - name.length()) > MAX_DISTANCE
        || countEnye(description) != countEnye(name)
        || osaDistance(description, name) > MAX_DISTANCE) {
      return false;
    }
    return numbers(description).equals(numbers(name))
        && singleLetters(description).equals(singleLetters(name));
  }

  /** Whether the two texts differ only by two swapped adjacent chars ("agau"/"agua"). */
  private static boolean isTransposition(String a, String b) {
    if (a.length() != b.length()) {
      return false;
    }
    for (int i = 0; i + 1 < a.length(); i++) {
      if (a.charAt(i) != b.charAt(i)) {
        return a.charAt(i) == b.charAt(i + 1) && a.charAt(i + 1) == b.charAt(i)
            && a.substring(i + 2).equals(b.substring(i + 2));
      }
    }
    return false;
  }

  private static long countEnye(String value) {
    return value.chars().filter(c -> c == 'ñ').count();
  }

  /** The numbers of the text, in order ("0,5", "33", "m8" gives "8"). */
  private static List<String> numbers(String value) {
    List<String> out = new ArrayList<>();
    Matcher matcher = NUMBER.matcher(value);
    while (matcher.find()) {
      out.add(matcher.group());
    }
    return out;
  }

  /** The tokens of the text that are a single letter, in order (sizes such as "l" or "m"). */
  static List<String> singleLetters(String value) {
    List<String> out = new ArrayList<>();
    for (String token : TOKEN_SEPARATOR.split(value)) {
      if (token.length() == 1 && Character.isLetter(token.charAt(0))) {
        out.add(token);
      }
    }
    return out;
  }

  /**
   * The optimal string alignment distance (Damerau-Levenshtein restricted: insertion, deletion,
   * substitution and transposition of two adjacent chars, each costing 1; no substring is edited
   * twice), over UTF-16 chars. Parity with {@code osaDistance} of the application.
   *
   * @param a one text
   * @param b the other
   * @return the number of edits
   */
  static int osaDistance(String a, String b) {
    int n = a.length();
    int m = b.length();
    int[][] d = new int[n + 1][m + 1];
    for (int i = 0; i <= n; i++) {
      d[i][0] = i;
    }
    for (int j = 0; j <= m; j++) {
      d[0][j] = j;
    }
    for (int i = 1; i <= n; i++) {
      for (int j = 1; j <= m; j++) {
        int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
        int best = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + cost);
        if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2)
            && a.charAt(i - 2) == b.charAt(j - 1)) {
          best = Math.min(best, d[i - 2][j - 2] + 1);
        }
        d[i][j] = best;
      }
    }
    return d[n][m];
  }
}
