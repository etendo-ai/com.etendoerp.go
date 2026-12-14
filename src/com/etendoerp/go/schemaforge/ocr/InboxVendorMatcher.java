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

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_CANDIDATES;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_MATCHED_BY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_NAME;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_SIMILARITY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_STATE;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.K_TAX_ID;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_AMBIGUOUS;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_LINKED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NEW;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.S_NONE;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.ScoredParty;

/**
 * Finds the vendor of an extracted document without asking anyone (ETP-6048, ETP-6361).
 *
 * <p>By tax id first, a binary rule with no bands: one vendor with that id (with or without its VAT
 * prefix) is the match, several are ambiguous (nothing preselected). Then an exact normalized name held
 * by a single vendor with no conflicting tax id is linked by name. Everything else, that is whenever the
 * tax id decided nothing (missing on a side, or not found), is scored by WHOLE-NAME similarity (0 to
 * 100, see {@link VendorNameNormalizer}: both names without accents, punctuation or legal suffix, so a
 * short name inside a longer one is never "contained = 100"): the best candidate from
 * {@value #LINK_MIN_PERCENT} % up is linked ({@code matchedBy: similarity}) with up to
 * {@value #SIMILAR_CANDIDATES} candidates, best first and the best flagged {@code probable}; below that
 * the vendor is {@code new} when the document names it and {@code none} when it does not, with no
 * candidates. A vendor whose tax id is present on both sides and different is another company: it is
 * never a candidate (its similarity is capped below the link threshold by leaving it out).</p>
 */
final class InboxVendorMatcher {

  /** Shortest cleaned tax id worth searching by. */
  static final int MIN_TAX_ID_LENGTH = 5;
  private static final int TAX_ID_LIMIT = 10;
  private static final int NAME_SEARCH_LIMIT = 100;
  private static final int CANDIDATE_LIMIT = InboxDocument.VENDOR_CANDIDATE_LIMIT;
  private static final String BY_TAX_ID = "taxId";
  private static final String BY_NAME = "name";
  /** Lowest whole-name similarity, in percent, worth listing as a candidate. */
  static final int SIMILARITY_FLOOR_PERCENT = 50;
  /** The best candidate's similarity, in percent, from which the vendor is linked (the band edge is inclusive). */
  static final int LINK_MIN_PERCENT = 70;
  /** Candidates kept for a vendor linked by similarity. */
  static final int SIMILAR_CANDIDATES = 3;
  /** Rows asked of the similarity search: more than kept, so tax-id conflicts can be dropped. */
  private static final int SIMILAR_SEARCH_LIMIT = 10;
  private static final int PERCENT_SCALE = 2;
  private static final BigDecimal LINK_MIN = BigDecimal.valueOf(LINK_MIN_PERCENT);
  /** Candidate flag: the one the panel tags as the most probable (ETP-6051). */
  private static final String K_PROBABLE = "probable";

  private final OcrLookups lookups;

  InboxVendorMatcher(OcrLookups lookups) {
    this.lookups = lookups;
  }

  /**
   * Matches one vendor.
   *
   * @param name  the vendor name as read, may be empty
   * @param taxId the vendor tax id as read, may be empty
   * @return {@code {state, matchedBy?, id?, name?, candidates}}
   * @throws JSONException when the object cannot be built
   */
  JSONObject match(String name, String taxId) throws JSONException {
    String clean = TaxIdNormalizer.clean(taxId);
    if (clean.length() >= MIN_TAX_ID_LENGTH) {
      List<Party> byTax = lookups.vendorsByTaxId(clean, TAX_ID_LIMIT);
      if (!byTax.isEmpty()) {
        return resolved(byTax, BY_TAX_ID);
      }
    }
    return matchByName(name, clean);
  }

  private JSONObject resolved(List<Party> parties, String matchedBy) throws JSONException {
    if (parties.size() == 1) {
      return linked(parties.get(0), matchedBy);
    }
    return ambiguous(withTaxIds(parties), matchedBy, false);
  }

  private JSONObject matchByName(String name, String cleanTaxId) throws JSONException {
    if (!OcrJson.filled(name)) {
      return result(S_NONE);
    }
    String wanted = OcrProductMatch.normalize(name);
    List<Party> exact = lookups.searchVendors(name, NAME_SEARCH_LIMIT).stream()
        .filter(row -> OcrProductMatch.normalize(row.name()).equals(wanted))
        .collect(Collectors.toList());
    if (exact.size() == 1) {
      return exactName(exact.get(0), cleanTaxId);
    }
    JSONObject similar = bySimilarity(name, cleanTaxId);
    return similar == null ? result(S_NEW) : similar;
  }

  /**
   * The vendor linked by whole-name similarity, or {@code null} when the best candidate is under
   * {@value #LINK_MIN_PERCENT} % (or none is left). The database answers best first, ties by name; the
   * order is applied again here after the tax-id conflicts are dropped, so the result is deterministic
   * whatever the lookups' collation: similarity descending, then name (case-insensitive), then id.
   */
  private JSONObject bySimilarity(String name, String cleanTaxId) throws JSONException {
    List<Scored> kept = new ArrayList<>();
    for (ScoredParty row : lookups.similarVendors(name, SIMILARITY_FLOOR_PERCENT,
        SIMILAR_SEARCH_LIMIT)) {
      String stored = lookups.vendorTaxId(row.party().id());
      if (!conflicts(cleanTaxId, stored)) {
        kept.add(new Scored(row.party(), stored,
            row.similarity().setScale(PERCENT_SCALE, RoundingMode.HALF_UP)));
      }
    }
    kept.sort(Comparator.comparing((Scored c) -> c.similarity).reversed()
        .thenComparing(c -> c.party.name(), String.CASE_INSENSITIVE_ORDER)
        .thenComparing(c -> c.party.id()));
    if (kept.isEmpty() || kept.get(0).similarity.compareTo(LINK_MIN) < 0) {
      return null;
    }
    Scored best = kept.get(0);
    JSONArray candidates = new JSONArray();
    List<Scored> listed = kept.subList(0, Math.min(kept.size(), SIMILAR_CANDIDATES));
    for (int i = 0; i < listed.size(); i++) {
      Scored cand = listed.get(i);
      candidates.put(new JSONObject().put(K_ID, cand.party.id()).put(K_NAME, cand.party.name())
          .put(K_TAX_ID, cand.taxId).put(K_SIMILARITY, cand.similarity.doubleValue())
          .put(K_PROBABLE, i == 0));
    }
    return linked(best.party, InboxDocument.MATCHED_SIMILARITY)
        .put(K_SIMILARITY, best.similarity.doubleValue()).put(K_CANDIDATES, candidates);
  }

  private static boolean conflicts(String cleanTaxId, String storedTaxId) {
    String stored = TaxIdNormalizer.clean(storedTaxId);
    return !cleanTaxId.isEmpty() && !stored.isEmpty()
        && !TaxIdNormalizer.idsMatch(cleanTaxId, stored);
  }

  /** The one vendor of that exact name: taken unless both sides carry a tax id and they differ. */
  private JSONObject exactName(Party party, String cleanTaxId) throws JSONException {
    String stored = lookups.vendorTaxId(party.id());
    return conflicts(cleanTaxId, stored) ? ambiguous(withTaxIds(List.of(party)), BY_NAME, false)
        : linked(party, BY_NAME);
  }

  private static JSONObject result(String state) throws JSONException {
    return new JSONObject().put(K_STATE, state).put(K_CANDIDATES, new JSONArray());
  }

  private static JSONObject linked(Party party, String matchedBy) throws JSONException {
    return result(S_LINKED).put(K_MATCHED_BY, matchedBy).put(K_ID, party.id())
        .put(K_NAME, party.name());
  }

  private List<Cand> withTaxIds(List<Party> parties) {
    return parties.stream().map(p -> new Cand(p, lookups.vendorTaxId(p.id())))
        .collect(Collectors.toList());
  }

  /**
   * Candidates in the given order. Every candidate carries {@code probable} explicitly: true on the
   * first only when {@code flagFirst} (the best is uniquely best), false on all others (the key is
   * absent only on legacy documents).
   */
  private static JSONObject ambiguous(List<Cand> cands, String matchedBy, boolean flagFirst)
      throws JSONException {
    JSONArray candidates = new JSONArray();
    List<Cand> kept = cands.subList(0, Math.min(cands.size(), CANDIDATE_LIMIT));
    for (int i = 0; i < kept.size(); i++) {
      Cand cand = kept.get(i);
      JSONObject json = new JSONObject().put(K_ID, cand.party.id()).put(K_NAME, cand.party.name())
          .put(K_TAX_ID, cand.taxId);
      json.put(K_PROBABLE, flagFirst && i == 0);
      candidates.put(json);
    }
    return result(S_AMBIGUOUS).put(K_MATCHED_BY, matchedBy).put(K_CANDIDATES, candidates);
  }

  /** A similarity candidate: the vendor, its stored tax id and its whole-name similarity. */
  private static final class Scored {
    private final Party party;
    private final String taxId;
    private final BigDecimal similarity;

    Scored(Party party, String taxId, BigDecimal similarity) {
      this.party = party;
      this.taxId = taxId;
      this.similarity = similarity;
    }
  }

  /** A vendor with its stored tax id, read once. */
  private static final class Cand {
    private final Party party;
    private final String taxId;

    Cand(Party party, String taxId) {
      this.party = party;
      this.taxId = taxId;
    }
  }
}
