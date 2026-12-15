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

import java.util.Locale;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

/**
 * The normal form of a company name the invoice inbox compares vendors by (ETP-6361): lower case, no
 * accents (the n-tilde included), no punctuation, single spaces, and no legal-form suffix such as
 * SL, S.L., SA, SLU, LDA, LTD, INC, GMBH, SRL, SPA, BV or LLC.
 *
 * <p>Two renderings of ONE rule, so the printed name and the stored names are always compared in
 * the same form: {@link #normalize} for the printed name, in Java, and {@link #sqlExpression} for the
 * stored names, in SQL (the similarity itself is PostgreSQL's {@code pg_trgm} {@code similarity()},
 * the very one the product search uses, so no trigram arithmetic is reimplemented here). The steps,
 * in order: fold the accented letters, drop the dots (so {@code S.L.} reads {@code SL}), lower case,
 * turn every run of non-alphanumerics into one space, trim, and remove each legal suffix that is a
 * whole word and not the first one (a name that STARTS with {@code Spa} keeps it).</p>
 */
public final class VendorNameNormalizer {

  /** Accented letters folded, paired by position with {@link #FOLDED}; the n-tilde included. */
  static final String ACCENTED =
      "áéíóúàèìòùäëïöüâêîôûçñÁÉÍÓÚÀÈÌÒÙÄËÏÖÜÂÊÎÔÛÇÑ";
  /** What each {@link #ACCENTED} letter folds to. */
  static final String FOLDED =
      "aeiouaeiouaeiouaeioucnAEIOUAEIOUAEIOUAEIOUCN";
  /** The legal-form suffixes removed, as whole words. */
  static final String[] LEGAL_SUFFIXES = { "sl", "slu", "sa", "sau", "lda", "ltd", "inc", "gmbh",
      "srl", "spa", "bv", "llc" };

  private static final String SUFFIX_ALTERNATION = String.join("|", LEGAL_SUFFIXES);
  private static final Pattern NON_ALPHANUMERIC = Pattern.compile("[\\W_]+",
      Pattern.UNICODE_CHARACTER_CLASS);
  private static final Pattern LEGAL_SUFFIX = Pattern.compile("\\s(?:" + SUFFIX_ALTERNATION
      + ")(?=\\s|$)");

  private VendorNameNormalizer() {
  }

  /**
   * The normal form of a printed name.
   *
   * @param name the name, may be {@code null}
   * @return the normal form, empty when nothing but punctuation or legal suffixes is left
   */
  public static String normalize(String name) {
    if (StringUtils.isBlank(name)) {
      return "";
    }
    String folded = StringUtils.replaceChars(name, ACCENTED, FOLDED).replace(".", "")
        .toLowerCase(Locale.ROOT);
    String spaced = NON_ALPHANUMERIC.matcher(folded).replaceAll(" ").trim();
    return LEGAL_SUFFIX.matcher(spaced).replaceAll("");
  }

  /**
   * The SQL expression that computes {@link #normalize} of a column, for PostgreSQL. The text has no
   * bind marker in it (no colon, no question mark outside a quoted literal).
   *
   * @param column the column or expression holding the name, e.g. {@code bp.name}
   * @return the expression
   */
  public static String sqlExpression(String column) {
    String folded = "lower(translate(replace(" + column + ", '.', ''), '" + ACCENTED + "', '"
        + FOLDED + "'))";
    String spaced = "btrim(regexp_replace(" + folded + ", '(\\W|_)+', ' ', 'g'))";
    return "regexp_replace(" + spaced + ", '\\s(" + SUFFIX_ALTERNATION + ")(?=\\s|$)', '', 'g')";
  }
}
