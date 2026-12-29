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

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.Candidate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;

/**
 * The vendors and products that ALREADY exist for what an inbox document says is new (ETP-6843),
 * judged with the very rules of the matcher but only the exact ones, so a confirmation can ask again,
 * right before it creates anything, whether another document of the same supplier got there first.
 *
 * <p>No similarity: a record that is merely alike is never linked behind the person's back. A vendor
 * is found by its tax id (with or without the VAT country prefix, {@link InboxVendorMatcher}'s first
 * step, one or several) or, when the document has no usable tax id, by an exact normalized name held
 * by a single vendor whose tax id does not conflict. A product is found by its exact normalized name
 * ({@link OcrProductMatch#normalizeProductName}), one or several.</p>
 */
public final class InboxExistingRecords {

  /** Shortest cleaned tax id that identifies a vendor. */
  public static final int MIN_TAX_ID_LENGTH = InboxVendorMatcher.MIN_TAX_ID_LENGTH;
  private static final int TAX_ID_LIMIT = 10;
  private static final int NAME_SEARCH_LIMIT = 100;

  private InboxExistingRecords() {
  }

  /**
   * The vendors a new vendor of this name and tax id already is. By tax id when the id is usable:
   * none, one, or several (the same company registered more than once); otherwise only a single
   * vendor of that exact normalized name with no conflicting tax id counts, and several of one name
   * answer none (nothing says which one the document means).
   *
   * @param lookups the lookups of the document type
   * @param name    the vendor name as read, may be blank
   * @param taxId   the vendor tax id as read, may be blank
   * @return the vendors, empty when there is none to link to
   */
  public static List<Party> vendors(OcrLookups lookups, String name, String taxId) {
    String clean = TaxIdNormalizer.clean(taxId);
    if (clean.length() >= MIN_TAX_ID_LENGTH) {
      return lookups.vendorsByTaxId(clean, TAX_ID_LIMIT);
    }
    if (!OcrJson.filled(name)) {
      return List.of();
    }
    String wanted = OcrProductMatch.normalize(name);
    List<Party> exact = lookups.searchVendors(name, NAME_SEARCH_LIMIT).stream()
        .filter(row -> OcrProductMatch.normalize(row.name()).equals(wanted))
        .collect(Collectors.toList());
    if (exact.size() != 1 || conflicts(clean, lookups.vendorTaxId(exact.get(0).id()))) {
      return List.of();
    }
    return exact;
  }

  /**
   * The key two documents of the same vendor share, to serialize their confirmations: the tax id
   * without its VAT prefix, else the normalized name. Empty when the document identifies nobody.
   *
   * @param name  the vendor name as read, may be blank
   * @param taxId the vendor tax id as read, may be blank
   * @return the key, empty when there is none
   */
  public static String vendorKey(String name, String taxId) {
    String clean = TaxIdNormalizer.clean(taxId);
    if (clean.length() >= MIN_TAX_ID_LENGTH) {
      return "tax:" + TaxIdNormalizer.stripVatPrefix(clean);
    }
    String normalized = OcrJson.filled(name) ? OcrProductMatch.normalize(name) : "";
    return normalized.isEmpty() ? "" : "name:" + normalized;
  }

  /**
   * The normal form products are compared by, also the key that serializes the creation of one.
   *
   * @param name the product name as read or typed
   * @return the normal form, empty when the name is blank
   */
  public static String productKey(String name) {
    return OcrProductMatch.normalizeProductName(name).trim();
  }

  /**
   * The products whose exact normalized name is this one (up to the search's candidate window).
   *
   * @param lookups the lookups of the document type
   * @param name    the name the product would be created with
   * @return the products, empty when there is none
   */
  public static List<Party> productsNamed(OcrLookups lookups, String name) {
    String wanted = productKey(name);
    if (wanted.isEmpty()) {
      return List.of();
    }
    List<List<Candidate>> found = lookups.productCandidates(List.of(name),
        InboxProductRanking.SEARCH_CANDIDATES);
    if (found.isEmpty()) {
      return List.of();
    }
    Set<String> seen = new HashSet<>();
    return found.get(0).stream().filter(c -> c.id() != null && seen.add(c.id()))
        .filter(c -> productKey(c.name()).equals(wanted))
        .map(c -> new Party(c.id(), c.name())).collect(Collectors.toList());
  }

  private static boolean conflicts(String cleanTaxId, String storedTaxId) {
    String stored = TaxIdNormalizer.clean(storedTaxId);
    return !cleanTaxId.isEmpty() && !stored.isEmpty()
        && !TaxIdNormalizer.idsMatch(cleanTaxId, stored);
  }
}
