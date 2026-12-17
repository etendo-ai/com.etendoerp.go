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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;

/**
 * Supplier history by PROXIMITY (ETP-6364): the products a vendor booked for a text that is not the
 * same as the line's but differs only by period noise, e.g. "Alquiler equipo de medida (13 días)"
 * booked last month and "(30 días)" this month. The identical-text history stays first and
 * untouched ({@code PurchaseInvoiceProductHistory}); this runs only when it found nothing.
 *
 * <p>A plain similarity threshold cannot separate those lines from "Término de potencia P1" vs "P2"
 * (87 %), "lote J629" vs "J630" (79 %) or "lote 12" vs "13" (78 %), so the rule has three parts, all
 * over the normalized texts (lower case, accents folded, whitespace collapsed):</p>
 * <ol>
 *   <li><b>Period noise is masked</b> on both sides: a number directly followed by a time unit
 *   ({@code dia(s)}, {@code mes(es)}, {@code semana(s)}, {@code año(s)}/{@code ano(s)}) becomes
 *   {@code #}, the unit stays. Month names, years such as "2026", standalone numbers and
 *   alphanumeric codes are NOT masked.</li>
 *   <li>The masked texts must be at least {@value #MIN_PERCENT} % similar, with the trigram measure of
 *   pg_trgm that the catalog search uses ({@link #similarityPercent}); the comparison is done in
 *   integers, so exactly {@value #MIN_PERCENT} % qualifies.</li>
 *   <li>Two guards: the alphanumeric code tokens (letters and digits mixed: "p1", "j629") and the
 *   remaining numbers must be identical on both sides.</li>
 * </ol>
 * The qualifying history lines are grouped by product, most frequent first, then most recent.
 * Why Java and not SQL: masking, the two guards and the grouping need tokenization anyway, the
 * input is already capped (see {@code PurchaseInvoiceProductHistory#MAX_PROXIMITY_TEXTS}), and the
 * logic needs no database.
 */
public final class InboxHistoryProximity {

  /** Lowest masked similarity, in percent, a history text needs (inclusive). */
  public static final int MIN_PERCENT = 90;
  /** Most products returned per description, as for the identical-text history. */
  public static final int MAX_PRODUCTS = 3;

  /** A number that does not continue a word or another number ("13", "0,5"). */
  private static final Pattern NUMBER_START = Pattern.compile("(?<![\\p{L}\\p{N}])\\d+(?:[.,]\\d+)?");
  /**
   * A time unit ("dias", "mes", "semanas", "años") right after optional blanks and not continued by a
   * letter or digit. CANON_EQ: the unit holds an n-tilde, so a decomposed one in the text still counts.
   */
  private static final Pattern TIME_UNIT = Pattern.compile(
      "\\s*(?:dias?|mes(?:es)?|semanas?|a[ñn]os?)(?![\\p{L}\\p{N}])", Pattern.CANON_EQ);
  private static final Pattern TOKEN_SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}]+");
  private static final String MASK = "#";

  /** One distinct normalized text of the vendor's history, booked to one product. */
  public static final class HistoryText {
    private final String term;
    private final String productId;
    private final String productName;
    private final int lineCount;
    private final String lastDate;

    /**
     * Describes a history text.
     *
     * @param term        the normalized text (as {@code PurchaseInvoiceProductHistory#normalize})
     * @param productId   the product it was booked to
     * @param productName the product name
     * @param lineCount   the lines booked with it
     * @param lastDate    the last invoice date as a sortable text (yyyyMMdd), may be {@code null}
     */
    public HistoryText(String term, String productId, String productName, int lineCount,
        String lastDate) {
      this.term = term;
      this.productId = productId;
      this.productName = productName;
      this.lineCount = lineCount;
      this.lastDate = lastDate == null ? "" : lastDate;
    }
  }

  private InboxHistoryProximity() {
  }

  /**
   * A history corpus with the work that does not depend on the description already done: the masked
   * text, the code and number tokens and the trigrams of every row are computed ONCE, so a document
   * with many lines does not repeat it per line. Build it with {@link #prepare}.
   */
  public static final class Corpus {
    private final List<Prepared> rows;

    private Corpus(List<Prepared> rows) {
      this.rows = rows;
    }

    /**
     * The products booked for texts near the description (see {@link InboxHistoryProximity#similar}).
     *
     * @param term the line's normalized description
     * @return the products, most frequent first, at most {@value #MAX_PRODUCTS}
     */
    public List<HistoryProduct> similar(String term) {
      return similarIn(term);
    }

    private static boolean atLeast(Set<String> left, Set<String> right, int percent) {
      int common = common(left, right);
      int union = left.size() + right.size() - common;
      return union > 0 && common * 100 >= percent * union;
    }

    private List<HistoryProduct> similarIn(String term) {
      if (term == null || term.isEmpty()) {
        return List.of();
      }
      String masked = mask(term);
      Set<String> trigrams = trigrams(masked);
      List<String> codes = codes(masked);
      List<String> numbers = numbers(masked);
      Map<String, int[]> counts = new LinkedHashMap<>();
      Map<String, String> names = new LinkedHashMap<>();
      Map<String, String> last = new LinkedHashMap<>();
      for (Prepared row : rows) {
        HistoryText text = row.text;
        if (text.term.equals(term)) {
          continue;
        }
        if (row.codes.equals(codes) && row.numbers.equals(numbers)
            && atLeast(trigrams, row.trigrams, MIN_PERCENT)) {
          counts.computeIfAbsent(text.productId, k -> new int[1])[0] += text.lineCount;
          names.putIfAbsent(text.productId, text.productName);
          last.merge(text.productId, text.lastDate, (a, b) -> a.compareTo(b) >= 0 ? a : b);
        }
      }
      List<String> ids = new ArrayList<>(counts.keySet());
      ids.sort(Comparator.comparing((String id) -> counts.get(id)[0]).reversed()
          .thenComparing(last::get, Comparator.reverseOrder())
          .thenComparing(Comparator.naturalOrder()));
      List<HistoryProduct> out = new ArrayList<>();
      for (String id : ids.subList(0, Math.min(ids.size(), MAX_PRODUCTS))) {
        out.add(new HistoryProduct(id, names.get(id), counts.get(id)[0]));
      }
      return out;
    }
  }

  /** One corpus row with its derived data. */
  private static final class Prepared {
    private final HistoryText text;
    private final List<String> codes;
    private final List<String> numbers;
    private final Set<String> trigrams;

    private Prepared(HistoryText text) {
      String masked = mask(text.term);
      this.text = text;
      this.codes = codes(masked);
      this.numbers = numbers(masked);
      this.trigrams = trigrams(masked);
    }
  }

  /**
   * Precomputes the derived data of a corpus once.
   *
   * @param corpus the vendor's distinct normalized history texts, with their products
   * @return the prepared corpus, reusable for every line of the document
   */
  public static Corpus prepare(List<HistoryText> corpus) {
    List<Prepared> rows = new ArrayList<>(corpus.size());
    for (HistoryText text : corpus) {
      if (text.productId != null && text.term != null) {
        rows.add(new Prepared(text));
      }
    }
    return new Corpus(rows);
  }

  /**
   * The products booked for texts near the description.
   *
   * @param term   the line's normalized description
   * @param corpus the vendor's distinct normalized history texts, with their products
   * @return the products, most frequent first, at most {@value #MAX_PRODUCTS}; empty when none
   */
  public static List<HistoryProduct> similar(String term, List<HistoryText> corpus) {
    return term == null || term.isEmpty() ? List.of() : prepare(corpus).similar(term);
  }

  /**
   * The text with its period noise masked: a number directly followed by a time unit becomes
   * {@code #} ("(13 dias)" gives "(# dias)").
   *
   * @param normalized the normalized text
   * @return the masked text
   */
  static String mask(String normalized) {
    Matcher number = NUMBER_START.matcher(normalized);
    Matcher unit = TIME_UNIT.matcher(normalized);
    StringBuilder out = new StringBuilder();
    int copied = 0;
    int from = 0;
    while (from <= normalized.length() && number.find(from)) {
      if (unit.region(number.end(), normalized.length()).lookingAt()) {
        out.append(normalized, copied, number.start()).append(MASK);
        copied = number.end();
        from = copied;
      } else {
        // The number may still end a longer run ("12,5,5 años": "5 años" qualifies): retry one char on.
        from = number.start() + 1;
      }
    }
    return out.append(normalized, copied, normalized.length()).toString();
  }

  /** The tokens mixing letters and digits ("p1", "j629"), sorted so only the multiset counts. */
  static List<String> codes(String masked) {
    List<String> out = new ArrayList<>();
    for (String token : TOKEN_SEPARATOR.split(masked)) {
      if (!token.isEmpty() && token.chars().anyMatch(Character::isLetter)
          && token.chars().anyMatch(Character::isDigit)) {
        out.add(token);
      }
    }
    Collections.sort(out);
    return out;
  }

  /** The tokens that are only digits, sorted. */
  static List<String> numbers(String masked) {
    List<String> out = new ArrayList<>();
    for (String token : TOKEN_SEPARATOR.split(masked)) {
      if (!token.isEmpty() && token.chars().allMatch(Character::isDigit)) {
        out.add(token);
      }
    }
    Collections.sort(out);
    return out;
  }

  /**
   * The trigram similarity of pg_trgm ({@code similarity()}), 0 to 100, for two texts.
   *
   * @param a one text
   * @param b the other
   * @return the percentage
   */
  public static double similarityPercent(String a, String b) {
    Set<String> left = trigrams(a);
    Set<String> right = trigrams(b);
    int common = common(left, right);
    int union = left.size() + right.size() - common;
    return union == 0 ? 0 : 100.0 * common / union;
  }

  private static int common(Set<String> left, Set<String> right) {
    Set<String> small = left.size() <= right.size() ? left : right;
    Set<String> large = small == left ? right : left;
    int common = 0;
    for (String trigram : small) {
      if (large.contains(trigram)) {
        common++;
      }
    }
    return common;
  }

  /**
   * The trigram set of pg_trgm: lower case; words are runs of letters and digits; each word is
   * padded with two spaces before and one after; every three consecutive chars, without repeats.
   */
  static Set<String> trigrams(String text) {
    Set<String> out = new HashSet<>();
    StringBuilder word = new StringBuilder();
    String lower = text.toLowerCase(Locale.ROOT);
    for (int i = 0; i <= lower.length(); i++) {
      char c = i < lower.length() ? lower.charAt(i) : ' ';
      if (Character.isLetterOrDigit(c)) {
        word.append(c);
      } else if (word.length() > 0) {
        String padded = "  " + word + " ";
        for (int j = 0; j + 3 <= padded.length(); j++) {
          out.add(padded.substring(j, j + 3));
        }
        word.setLength(0);
      }
    }
    return out;
  }
}
