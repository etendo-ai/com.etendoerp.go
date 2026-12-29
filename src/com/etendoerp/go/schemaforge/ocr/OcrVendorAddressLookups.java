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

import java.util.Optional;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.CountryFacts;

/**
 * The questions about the country and the locations of a vendor the invoice inbox asks (ETP-6843),
 * split from {@link OcrLookups} to keep that interface within the size Sonar allows. Every method has a
 * safe default, so an implementation that cannot ask never lets an address be created.
 */
public interface OcrVendorAddressLookups {

  /**
   * The ISO code and EU flag of the country a printed name stands for, resolved as
   * {@link OcrLookups#countryIdByPrinted} does (ETP-6843: the seed of the vendor's tax id key).
   *
   * <p>Default: unknown, which the suggestion reads as the default country.</p>
   *
   * @param printed the country as printed or typed, may be blank
   * @return the facts, empty when the country is not resolved
   */
  default Optional<CountryFacts> countryFactsByPrinted(String printed) {
    return Optional.empty();
  }

  /**
   * Whether the vendor has ANY active location (of the client of the tenant), whatever its flags
   * (ETP-6843 CP-01: {@link OcrLookups#vendorAddress} only sees the bill-to ones). Told apart: a vendor
   * with no location at all can be given one at confirm; one that has locations but no bill-to one
   * cannot (nothing is marked or created).
   *
   * <p>Default: {@code true}, so a lookup that cannot ask never lets an address be created.</p>
   *
   * @param vendorId the partner id
   * @return {@code false} only when it is known the vendor has no active location
   */
  default boolean vendorHasActiveLocation(String vendorId) {
    return true;
  }

  /**
   * Whether the user may write in the organization of the vendor (ETP-6843 CP-01): the location created
   * for an existing vendor takes the VENDOR's organization, which the Contacts handler writes in admin
   * mode without any check, so a vendor of {@code *} or of an organization outside the role's writable
   * ones is never given an address from the inbox (the person adds it in Contacts). One rule for the
   * review and the confirmation: {@code InvoiceInboxVendorAddressRefresh.vendorWritable}.
   *
   * <p>Default: {@code true} (the confirmation asks again and keeps its own refusal).</p>
   *
   * @param vendorId the partner id
   * @return {@code false} when the address of this vendor cannot be created from the inbox
   */
  default boolean vendorOrganizationWritable(String vendorId) {
    return true;
  }
}
