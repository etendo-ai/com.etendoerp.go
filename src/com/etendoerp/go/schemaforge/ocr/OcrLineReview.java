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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Tax;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.TaxAnswer;

/**
 * The lines part of the review (ETP-5715): for each line, which product it is and which tax it takes,
 * the two things the application's lines review settles.
 *
 * <p><b>Products</b> come from the similarity search ({@link OcrProductMatch}): one same-name product,
 * or the single highest candidate at 90% similarity or more, is an {@code auto_matched} proposal;
 * anything else is only a suggestion, and nothing similar is {@code none}. Each line also offers
 * {@code skip}, because the server rejects a line without a product.</p>
 *
 * <p><b>Supplier memory</b> (ETP-6364): once the user has chosen the vendor, and when the line entity
 * keeps the OCR memory, the product is decided exactly as the invoice inbox decides it
 * ({@link InboxProductDecision}: the vendor's history first, then the whole-string ranking), mapped to
 * the same states: a history or same-name product is {@code auto_matched}; the best candidate from
 * 70 % is a {@code suggested} one the user must confirm; anything else is {@code none} with the
 * candidates listed. The decision says where it came from in {@code matchedBy}. While no vendor is
 * chosen, the memory is also applied PROVISIONALLY for a single exact-name suggested vendor: every
 * product decision then carries {@code basedOnSuggestedVendor: true} and the batch template holds a
 * placeholder instead of the product id. With no chosen vendor and no such suggestion, or for an entity
 * with no memory, the policy above applies.</p>
 *
 * <p><b>Taxes</b> are never searched by label. A printed rate is resolved by the server's
 * default-tax rule for the vendor's address (one lookup per distinct rate); a line with no printed
 * rate is left without a tax, so the default of the form applies (<i>no_rate</i>, informative, not a
 * question); a rate no tax matches is reported as <i>no_tax_at_rate</i>.</p>
 */
final class OcrLineReview {

  private static final String LINE_PREFIX = "line_";
  private static final String KEY_ID = "id";
  private static final String KEY_TYPE = "type";
  private static final String KEY_STATE = "state";
  private static final String KEY_RATE = "rate";
  private static final String KEY_INDEX = "lineIndex";
  private static final String KEY_BLOCKING = "blocking";
  private static final String KEY_NAME = "name";
  private static final String KEY_OPTIONS = "options";
  private static final String KEY_DESCRIPTION = "description";
  private static final String KEY_QUANTITY = "quantity";
  private static final String KEY_EXPLANATION = "explanation";
  private static final String KEY_TAX = "tax";
  private static final String KEY_CANDIDATES = "candidates";
  private static final String STATE_RESOLVED = "resolved";
  private static final String KEY_MATCHED_BY = "matchedBy";
  private static final String KEY_SIMILARITY = "similarity";
  private static final String KEY_SIMILARITY_PERCENT = "similarityPercent";
  private static final String KEY_CANDIDATES_FROM = "candidatesFrom";
  private static final String MATCHED_TYPO = "typo";
  /** Marks a value computed for a vendor that is only a suggestion (taxes and, ETP-6364, products). */
  static final String KEY_BASED_ON_SUGGESTED_VENDOR = "basedOnSuggestedVendor";
  private static final String OPTION_USE_MATCH = "use_match";
  private static final String OPTION_USE_SUGGESTION = "use_suggestion";

  /** The product decision of a line and the product id the batch template carries, if certain. */
  private static final class ProductOutcome {
    private final JSONObject decision;
    private final String autoMatchedId;

    private ProductOutcome(JSONObject decision, String autoMatchedId) {
      this.decision = decision;
      this.autoMatchedId = autoMatchedId;
    }
  }

  private final OcrLookups lookups;
  private final String spec;
  private final JSONArray documentLines = new JSONArray();
  private final List<JSONObject> decisions = new ArrayList<>();
  private final List<JSONObject> notices = new ArrayList<>();
  private final List<JSONObject> operations = new ArrayList<>();
  private final Map<String, TaxAnswer> taxByRate = new HashMap<>();
  private boolean vendorChosen;

  OcrLineReview(OcrLookups lookups, String spec) {
    this.lookups = lookups;
    this.spec = spec;
  }

  JSONArray documentLines() {
    return documentLines;
  }

  List<JSONObject> decisions() {
    return decisions;
  }

  List<JSONObject> notices() {
    return notices;
  }

  List<JSONObject> operations() {
    return operations;
  }

  /**
   * Reviews every line.
   *
   * @param lines          the sanitized {@code line_items}
   * @param locationId     the vendor's address, {@code null} when unknown (taxes stay pending)
   * @param invoiceDate    the detected date as ISO, or {@code null}
   * @param chosenVendorId the vendor the user already chose, or {@code null}: while it is only a
   *                       suggestion the taxes resolved for its address are provisional and the
   *                       template does not carry them; the supplier's product memory is consulted
   *                       only for a single exact-name suggested vendor, as provisional (see
   *                       {@link #review(JSONArray, String, String, String, String)})
   * @throws JSONException when a body cannot be built
   */
  void review(JSONArray lines, String locationId, String invoiceDate, String chosenVendorId)
      throws JSONException {
    review(lines, locationId, invoiceDate, chosenVendorId, null);
  }

  /**
   * Reviews every line, optionally with the memory of a SUGGESTED vendor (ETP-6364).
   *
   * @param suggestedVendorId the single exact-name vendor suggested while no vendor was chosen, or
   *                          {@code null}: when the entity has memory, the same shared decision runs for
   *                          it and every product decision says {@code basedOnSuggestedVendor: true}
   *                          (provisional, like the taxes); ignored when a vendor was chosen
   */
  void review(JSONArray lines, String locationId, String invoiceDate, String chosenVendorId,
      String suggestedVendorId) throws JSONException {
    this.vendorChosen = chosenVendorId != null;
    String memoryVendorId = chosenVendorId != null ? chosenVendorId : suggestedVendorId;
    List<JSONObject> items = new ArrayList<>();
    List<String> descriptions = new ArrayList<>();
    for (int i = 0; i < lines.length(); i++) {
      JSONObject item = lines.optJSONObject(i);
      items.add(item);
      descriptions.add(OcrJson.str(item, KEY_DESCRIPTION));
    }
    if (items.isEmpty()) {
      notices.add(OcrJson.notice("no_lines", "No line items were read from the document."));
      return;
    }
    // ETP-6364: the same decision as the invoice inbox, for a chosen vendor of an entity with memory.
    InboxProductDecision.Batch shared = sharedDecisions(memoryVendorId, descriptions);
    // ETP-6364: provisional only when the memory ran for a suggested vendor, never for a chosen one.
    boolean provisional = shared != null && chosenVendorId == null;
    List<List<Candidate>> candidates = shared == null ? lookups.productCandidates(descriptions)
        : List.of();
    for (int i = 0; i < items.size(); i++) {
      ProductOutcome product = shared != null ? provisionalOrChosen(i, shared, provisional)
          : legacyProduct(i, OcrJson.str(items.get(i), KEY_DESCRIPTION), candidatesOf(candidates, i));
      reviewLine(i, items.get(i), product, locationId, invoiceDate);
    }
  }

  private static List<Candidate> candidatesOf(List<List<Candidate>> candidates, int index) {
    return index < candidates.size() ? candidates.get(index) : List.of();
  }

  /** The shared decision of every line, {@code null} without a memory vendor or for an entity without memory. */
  private InboxProductDecision.Batch sharedDecisions(String memoryVendorId,
      List<String> descriptions) {
    Optional<List<List<HistoryProduct>>> history = memoryVendorId == null ? Optional.empty()
        : lookups.productHistory(memoryVendorId, descriptions);
    return history.isPresent()
        ? InboxProductDecision.decideAll(lookups, memoryVendorId, history, descriptions) : null;
  }

  /** The product of a line from the shared decision, flagged when the vendor is only a suggestion. */
  private static ProductOutcome provisionalOrChosen(int index, InboxProductDecision.Batch shared,
      boolean provisional) throws JSONException {
    ProductOutcome product = sharedProduct(index, shared.decisions().get(index));
    if (provisional) {
      product.decision.put(KEY_BASED_ON_SUGGESTED_VENDOR, true);
    }
    return product;
  }

  private void reviewLine(int index, JSONObject item, ProductOutcome product, String locationId,
      String invoiceDate) throws JSONException {
    JSONObject taxDecision = taxDecision(index, OcrJson.decimal(item, "tax_rate"), locationId,
        invoiceDate);
    decisions.add(product.decision);
    decisions.add(taxDecision);
    documentLines.put(documentLine(index, item, taxDecision));
    String taxId = STATE_RESOLVED.equals(taxDecision.getString(KEY_STATE))
        ? taxDecision.getJSONObject("tax").getString(KEY_ID) : null;
    if (taxId != null && !vendorChosen) {
      taxId = "{tax of line " + index + ": call again with vendor_id once the user chose the vendor}";
    }
    String productId = product.autoMatchedId != null ? product.autoMatchedId
        : "{decision line_" + index + "_product}";
    if (product.decision.optBoolean(KEY_BASED_ON_SUGGESTED_VENDOR, false)) {
      // ETP-6364: a product decided from a SUGGESTED vendor's memory is provisional like the tax:
      // the template never carries its literal id.
      productId = "{product of line " + index
          + ": call again with vendor_id once the user chose the vendor}";
    }
    operations.add(OcrBatchTemplate.line(spec, index, productId,
        new BigDecimal[] { OcrJson.decimal(item, KEY_QUANTITY), OcrJson.decimal(item, "unit_price") },
        taxId));
  }

  /** The catalog policy of the standalone review ({@link OcrProductMatch}). */
  private ProductOutcome legacyProduct(int index, String description, List<Candidate> candidates)
      throws JSONException {
    OcrProductMatch match = OcrProductMatch.classify(description, candidates);
    boolean auto = match.state() == OcrProductMatch.State.AUTO_MATCHED;
    return new ProductOutcome(productDecision(index, match, candidates),
        auto ? match.chosen().id() : null);
  }

  /**
   * The decision the invoice inbox would take ({@link InboxProductDecision}), in the review's
   * states: history or same name is {@code auto_matched}; the best from 70 %, or the one product a
   * single edit away ({@code matchedBy: typo}, no similarity), is {@code suggested} (the user confirms
   * it); an ambiguous history, candidates under 70 % or nothing is {@code none},
   * with the candidates listed when there are any. Every state offers pick, create and skip.
   */
  private static ProductOutcome sharedProduct(int index, InboxProductDecision shared)
      throws JSONException {
    InboxProductDecision.Kind kind = shared.kind();
    boolean auto = kind == InboxProductDecision.Kind.HISTORY
        || kind == InboxProductDecision.Kind.HISTORY_SIMILAR
        || kind == InboxProductDecision.Kind.EXACT;
    boolean typo = kind == InboxProductDecision.Kind.TYPO;
    boolean suggested = kind == InboxProductDecision.Kind.SUGGESTED || typo;
    JSONObject decision = new JSONObject().put(KEY_ID, LINE_PREFIX + index + "_product")
        .put(KEY_TYPE, "product").put(KEY_INDEX, index)
        .put(KEY_STATE, stateOf(auto, suggested))
        .put(KEY_BLOCKING, !auto);
    JSONArray options = new JSONArray();
    if (auto) {
      decision.put("match", pick(shared)).put(KEY_MATCHED_BY,
          kind == InboxProductDecision.Kind.EXACT ? InboxDocument.MATCHED_EXACT
              : InboxDocument.MATCHED_HISTORY);
      options.put(OPTION_USE_MATCH);
    } else if (suggested) {
      JSONObject suggestion = pick(shared);
      if (!typo) {
        suggestion.put(KEY_SIMILARITY_PERCENT, shared.chosenSimilarity().doubleValue());
      }
      decision.put("suggestion", suggestion)
          .put(KEY_MATCHED_BY, typo ? MATCHED_TYPO : InboxDocument.MATCHED_SUGGESTED);
      options.put(OPTION_USE_SUGGESTION);
    }
    decision.put(KEY_CANDIDATES, sharedCandidates(shared));
    if (kind == InboxProductDecision.Kind.HISTORY_CHOICE) {
      decision.put(KEY_CANDIDATES_FROM, "history");
    }
    if (shared.byProximity()) {
      // ETP-6364: the history text was near, not identical ("(13 días)" booked, "(30 días)" printed).
      decision.put(InboxDocument.K_HISTORY_MATCH, InboxDocument.HISTORY_MATCH_SIMILAR);
    }
    options.put("pick").put("create").put("skip");
    decision.put(KEY_OPTIONS, options);
    return new ProductOutcome(decision, auto ? shared.chosen().id() : null);
  }

  private static String stateOf(boolean auto, boolean suggested) {
    if (auto) {
      return "auto_matched";
    }
    return suggested ? "suggested" : "none";
  }

  private static JSONObject pick(InboxProductDecision shared) throws JSONException {
    return new JSONObject().put(KEY_ID, shared.chosen().id()).put(KEY_NAME, shared.chosen().name());
  }

  private static JSONArray sharedCandidates(InboxProductDecision shared) throws JSONException {
    JSONArray list = new JSONArray();
    if (shared.kind() == InboxProductDecision.Kind.TYPO) {
      return list.put(pick(shared));
    }
    if (shared.kind() == InboxProductDecision.Kind.HISTORY_CHOICE) {
      for (HistoryProduct past : shared.alternatives()) {
        list.put(new JSONObject().put(KEY_ID, past.id()).put(KEY_NAME, past.name()));
      }
      return list;
    }
    for (InboxProductRanking.Ranked ranked : shared.ranked()) {
      list.put(candidate(ranked.candidate()).put(KEY_SIMILARITY_PERCENT,
          ranked.similarity().doubleValue()));
    }
    return list;
  }

  private JSONObject productDecision(int index, OcrProductMatch match, List<Candidate> candidates)
      throws JSONException {
    JSONObject decision = new JSONObject().put(KEY_ID, LINE_PREFIX + index + "_product")
        .put(KEY_TYPE, "product").put(KEY_INDEX, index).put(KEY_STATE, match.state().code())
        .put(KEY_BLOCKING, match.state() != OcrProductMatch.State.AUTO_MATCHED);
    if (match.chosen() != null) {
      decision.put(match.state() == OcrProductMatch.State.AUTO_MATCHED ? "match" : "suggestion",
          candidate(match.chosen()));
    }
    JSONArray list = new JSONArray();
    for (Candidate candidate : candidates) {
      list.put(candidate(candidate));
    }
    decision.put(KEY_CANDIDATES, list);
    JSONArray options = new JSONArray();
    if (match.state() == OcrProductMatch.State.SUGGESTED) {
      options.put(OPTION_USE_SUGGESTION);
    } else if (match.state() == OcrProductMatch.State.AUTO_MATCHED) {
      options.put(OPTION_USE_MATCH);
    }
    options.put("pick").put("create").put("skip");
    return decision.put(KEY_OPTIONS, options);
  }

  private static JSONObject candidate(Candidate candidate) throws JSONException {
    JSONObject out = new JSONObject().put(KEY_ID, candidate.id()).put(KEY_NAME, candidate.name());
    if (candidate.similarity() != null) {
      out.put(KEY_SIMILARITY, candidate.similarity());
    }
    return out;
  }

  private JSONObject taxDecision(int index, BigDecimal rate, String locationId, String invoiceDate)
      throws JSONException {
    JSONObject decision = new JSONObject().put(KEY_ID, LINE_PREFIX + index + "_tax")
        .put(KEY_TYPE, "tax").put(KEY_INDEX, index).put(KEY_BLOCKING, false);
    if (rate == null) {
      return decision.put(KEY_STATE, "no_rate").put(KEY_EXPLANATION, "No tax rate is printed on "
          + "this line: the tax is left empty and the application's default for the product "
          + "applies when the invoice is created.");
    }
    if (locationId == null) {
      return decision.put(KEY_STATE, "pending_vendor").put(KEY_EXPLANATION, "The tax depends on "
          + "the vendor's address: it is resolved once a vendor is chosen (call again with "
          + "vendor_id).");
    }
    TaxAnswer answer = taxByRate.computeIfAbsent(rate.stripTrailingZeros().toPlainString(),
        key -> lookups.defaultTax(locationId, invoiceDate, rate));
    if (!answer.known()) {
      return decision.put(KEY_STATE, "unknown");
    }
    if (answer.chosen() == null) {
      return decision.put(KEY_STATE, "no_tax_at_rate").put(KEY_CANDIDATES, taxes(answer.candidates()))
          .put(KEY_EXPLANATION, "No purchase tax has the printed rate. The tax is left empty and the "
              + "default applies; ask the user whether to pick one.");
    }
    decision.put(KEY_STATE, STATE_RESOLVED).put(KEY_TAX, tax(answer.chosen()))
        .put(KEY_CANDIDATES, taxes(answer.candidates()));
    return vendorChosen ? decision : decision.put(KEY_BASED_ON_SUGGESTED_VENDOR, true);
  }

  private static JSONArray taxes(List<Tax> taxes) throws JSONException {
    JSONArray out = new JSONArray();
    for (Tax tax : taxes) {
      out.put(tax(tax));
    }
    return out;
  }

  private static JSONObject tax(Tax tax) throws JSONException {
    return new JSONObject().put(KEY_ID, tax.id()).put(KEY_NAME, tax.name())
        .put(KEY_RATE, tax.rate() == null ? JSONObject.NULL : tax.rate().doubleValue());
  }

  private static JSONObject documentLine(int index, JSONObject item, JSONObject taxDecision)
      throws JSONException {
    JSONObject tax = new JSONObject().put(KEY_STATE, taxDecision.getString(KEY_STATE));
    if (taxDecision.has(KEY_TAX)) {
      tax.put(KEY_TAX, taxDecision.getJSONObject(KEY_TAX));
    }
    return new JSONObject().put("index", index)
        .put(KEY_DESCRIPTION, OcrJson.str(item, KEY_DESCRIPTION))
        .put(KEY_QUANTITY, valueOrNull(item, KEY_QUANTITY))
        .put("unitPrice", valueOrNull(item, "unit_price"))
        .put("taxLabel", OcrJson.str(item, "tax_label"))
        .put("taxRate", valueOrNull(item, "tax_rate"))
        .put(KEY_TAX, tax);
  }

  private static Object valueOrNull(JSONObject item, String key) {
    BigDecimal value = OcrJson.decimal(item, key);
    return value == null ? JSONObject.NULL : value.doubleValue();
  }
}
