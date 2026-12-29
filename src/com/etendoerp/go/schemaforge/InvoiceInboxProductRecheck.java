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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_MATCHED_BY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_PRODUCT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NEW;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.ocr.InboxLineMatcher;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;

/**
 * The lines of an inbox document whose product is a stale decision of the matcher, and the products
 * a vendor already books them to (ETP-6843): shared by {@link InvoiceInboxConfirmRematch} and
 * {@link InvoiceInboxSiblingRelink}, so both read the same lines the same way.
 *
 * <p>A line is STALE when its product is {@code new} and nobody but the matcher decided it. A product
 * the person created on purpose ({@code userCreated}) is theirs and is never looked at.</p>
 */
final class InvoiceInboxProductRecheck {

  private InvoiceInboxProductRecheck() {
  }

  /** The positions of the lines whose product is {@code new} and not {@code userCreated}. */
  static List<Integer> staleNewLines(JSONArray lines) {
    List<Integer> positions = new ArrayList<>();
    for (int i = 0; lines != null && i < lines.length(); i++) {
      JSONObject line = lines.optJSONObject(i);
      JSONObject product = line == null ? null : line.optJSONObject(K_PRODUCT);
      if (product != null && S_NEW.equals(product.optString(K_STATE, ""))
          && !product.optBoolean(InvoiceInboxApplyResolution.USER_CREATED, false)) {
        positions.add(i);
      }
    }
    return positions;
  }

  /**
   * What the matcher answers now, for the vendor, to the printed text of each of these lines, keeping
   * only the confident answers: a product the document's own text is linked to (the vendor's
   * {@code history}) or the one product of that exact name ({@code exact}), whichever the caller accepts.
   * Never a similarity. A line with no printed text is not asked.
   *
   * @param lookups       the lookups of the document type
   * @param vendorId      the vendor the lines are read against
   * @param extractedData the stored extraction of the row (the printed text of the lines)
   * @param lines         the lines of the document
   * @param positions     the lines to ask about
   * @param accepted      the {@code matchedBy} values to keep
   * @return the decision by position, in position order
   * @throws JSONException when a decision cannot be read
   */
  static Map<Integer, JSONObject> confident(OcrLookups lookups, String vendorId,
      String extractedData, JSONArray lines, List<Integer> positions, Set<String> accepted)
      throws JSONException {
    JSONArray original = InvoiceInboxSourceText.originalLines(extractedData);
    List<Integer> asked = new ArrayList<>();
    List<String> descriptions = new ArrayList<>();
    for (int position : positions) {
      String printed = StringUtils.defaultString(
          InvoiceInboxSourceText.forLine(original, lines.optJSONObject(position), Integer.MAX_VALUE));
      if (!printed.isEmpty()) {
        asked.add(position);
        descriptions.add(printed);
      }
    }
    Map<Integer, JSONObject> kept = new LinkedHashMap<>();
    if (asked.isEmpty()) {
      return kept;
    }
    List<JSONObject> decisions = InboxLineMatcher.resolveProducts(lookups, vendorId, descriptions);
    for (int i = 0; i < asked.size() && i < decisions.size(); i++) {
      JSONObject decision = decisions.get(i);
      if (S_LINKED.equals(decision.optString(K_STATE, ""))
          && accepted.contains(decision.optString(K_MATCHED_BY, ""))
          && !decision.optString(K_ID, "").isEmpty()) {
        kept.put(asked.get(i), decision);
      }
    }
    return kept;
  }
}
