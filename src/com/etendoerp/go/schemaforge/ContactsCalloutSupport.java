/*
 *************************************************************************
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
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import java.util.Set;

import org.codehaus.jettison.json.JSONObject;

/**
 * Callout post-processing shared by the {@code C_BPartner} entities of the contacts spec
 * ({@code businessPartner}, {@code customer}, {@code vendorCreditor}). Not a framework util:
 * each of those customizations calls it explicitly, and no other spec uses it.
 *
 * <p><b>Why (ETP-5673).</b> Core's {@code SE_PaymentMethod_FinAccount} callout — wired to
 * {@code FIN_Paymentmethod_ID} and {@code PO_Paymentmethod_ID} — always answers
 * {@code inpismulticurrencyenabled} (an auxiliary value for the Classic payment windows it was
 * designed for), which is NOT a column of {@code C_BPartner}. With no column to map it to,
 * {@code NeoCalloutService} keeps the raw name and emits it in {@code updates} as
 * {@code ismulticurrencyenabled}. The SPA applies every callout update to the form, and since a
 * saved record never carries that key, the form compares dirty forever ("unsaved changes" after
 * every save). The key means nothing on a business partner, so it is dropped here.
 *
 * <p>Deliberately targeted, not a general filter: if another core callout turns out to return a
 * non-column key on another window, that is the moment to generalise (see the schema_forge repo,
 * {@code docs/feedback.md}).
 */
public final class ContactsCalloutSupport {

  /** Callout keys that are not columns of {@code C_BPartner}; see the class javadoc. */
  static final Set<String> NON_COLUMN_CALLOUT_KEYS = Set.of("ismulticurrencyenabled");

  private static final String KEY_UPDATES = "updates";
  private static final String KEY_COMBOS = "combos";

  private ContactsCalloutSupport() {
  }

  /**
   * Removes {@link #NON_COLUMN_CALLOUT_KEYS} from the callout response held in the context's
   * {@code previousResult}, mutating it in place.
   *
   * @param ctx the post-hook context of a CALLOUT request
   * @return the (mutated) previous result when a key was removed, {@code null} when there was
   *     nothing to remove — so the dispatcher keeps the response untouched
   */
  public static NeoResponse stripNonColumnCalloutKeys(NeoContext ctx) {
    NeoResponse previous = ctx.getPreviousResult();
    if (previous == null || previous.getBody() == null) {
      return null;
    }
    JSONObject body = previous.getBody();
    boolean removed = removeKeys(body.optJSONObject(KEY_UPDATES));
    removed |= removeKeys(body.optJSONObject(KEY_COMBOS));
    return removed ? previous : null;
  }

  private static boolean removeKeys(JSONObject section) {
    if (section == null) {
      return false;
    }
    boolean removed = false;
    for (String key : NON_COLUMN_CALLOUT_KEYS) {
      removed |= section.remove(key) != null;
    }
    return removed;
  }
}
