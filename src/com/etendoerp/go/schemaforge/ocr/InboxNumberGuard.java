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
import java.util.List;

/**
 * The number guard of the catalog preselection (ETP-6364, QA CP-9/CP-10): two product texts that are
 * similar as whole strings but carry DIFFERENT numbers or codes ("Archivadores A7" and "A4",
 * "Portaminas 0,5 mm" and "0,7 mm", "Notas 74 x 76" and "76 x 76") are not the same product, so a
 * candidate in that situation is never preselected for the user.
 *
 * <p>It reuses the token extractors of the other two rules instead of tokenizing again:
 * {@link InboxHistoryProximity#codes} (tokens mixing letters and digits: "a4", "500ml", "j629") and
 * {@link InboxHistoryProximity#numbers} (digit-only tokens, so "0,5" is "0" and "5"), and
 * {@link InboxProductTypo#singleLetters} (sizes such as "l" or "m"). The comparison is deliberately
 * conservative: the texts "carry different numbers" only when</p>
 * <ul>
 *   <li>their code tokens differ as a multiset, a code on ONE side only included ("etiquetas 500ml"
 *       against "etiquetas"): a code names a variant, so its absence is a difference; or</li>
 *   <li>BOTH sides have digit-only tokens and those differ as a multiset ("74 x 76" against
 *       "76 x 76", "0,5" against "0,7"); or</li>
 *   <li>BOTH sides have single-letter tokens and those differ ("talla m" against "talla l").</li>
 * </ul>
 * <p>A plain number or single letter on one side only ("cerveza pack 12" against "cerveza") is NOT a
 * difference: the other text just does not state it.</p>
 */
final class InboxNumberGuard {

  private InboxNumberGuard() {
  }

  /**
   * Whether the two texts carry compatible numbers and codes.
   *
   * @param description the line description (any case or accents)
   * @param name        the candidate's name (any case or accents)
   * @return {@code false} when preselecting {@code name} for {@code description} is unsafe
   */
  static boolean compatible(String description, String name) {
    String a = OcrProductMatch.normalizeProductName(description);
    String b = OcrProductMatch.normalizeProductName(name);
    if (!InboxHistoryProximity.codes(a).equals(InboxHistoryProximity.codes(b))) {
      return false;
    }
    return bothFilledAndEqual(InboxHistoryProximity.numbers(a), InboxHistoryProximity.numbers(b))
        && bothFilledAndEqual(InboxProductTypo.singleLetters(a), InboxProductTypo.singleLetters(b));
  }

  /** True unless both lists are non-empty and differ as multisets. */
  private static boolean bothFilledAndEqual(List<String> left, List<String> right) {
    if (left.isEmpty() || right.isEmpty()) {
      return true;
    }
    List<String> l = new ArrayList<>(left);
    List<String> r = new ArrayList<>(right);
    Collections.sort(l);
    Collections.sort(r);
    return l.equals(r);
  }
}
