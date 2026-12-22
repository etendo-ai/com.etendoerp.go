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

import java.util.List;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.schemaforge.util.AddressLineSplitter;

/**
 * The address a LINKED vendor that has no active location would be created with at confirm (ETP-6843
 * CP-01), built from what the document prints with the very rules of a NEW vendor's address: the keys
 * of {@code vendor.extracted}, and, with the {@code structured-address-for-sepa} flag on, the printed
 * line split into street, building number and building name ({@link AddressLineSplitter}); with the
 * flag off the line stays whole. The person reviews and edits it in the panel; the confirmation uses it
 * as shown there.
 */
public final class InboxAddressDraft {

  private static final String K_ADDRESS = "address";
  private static final String K_POSTAL_CODE = "postalCode";
  private static final String K_CITY = "city";
  private static final String K_COUNTRY = "country";
  private static final String K_COUNTRY_NAME = "countryName";
  private static final String K_BUILDING_NUMBER = "buildingNumber";
  private static final String K_BUILDING_NAME = "buildingName";
  private static final List<String> KEYS = List.of(K_ADDRESS, "address2", K_POSTAL_CODE, K_CITY,
      K_COUNTRY, K_COUNTRY_NAME, "region", "regionName", K_BUILDING_NUMBER, K_BUILDING_NAME);

  private InboxAddressDraft() {
  }

  /**
   * Whether the extraction carries an address to offer: the same rule as a new vendor's flat address
   * (any of the printed address, postal code, city or country).
   *
   * @param extracted the {@code vendor.extracted} block, may be {@code null}
   * @return {@code true} when there is something to pre-fill
   */
  public static boolean usable(JSONObject extracted) {
    return extracted != null && (filled(extracted, K_ADDRESS) || filled(extracted, K_POSTAL_CODE)
        || filled(extracted, K_CITY) || filled(extracted, K_COUNTRY)
        || filled(extracted, K_COUNTRY_NAME));
  }

  /**
   * The draft of an extraction.
   *
   * @param extracted  the {@code vendor.extracted} block
   * @param structured whether the line is split into street, number and building name
   * @return a new object with the address keys that are filled
   * @throws JSONException when the object cannot be built
   */
  public static JSONObject from(JSONObject extracted, boolean structured) throws JSONException {
    JSONObject draft = new JSONObject();
    for (String key : KEYS) {
      if (filled(extracted, key)) {
        draft.put(key, extracted.optString(key, "").trim());
      }
    }
    if (structured && !filled(draft, K_BUILDING_NUMBER) && !filled(draft, K_BUILDING_NAME)
        && filled(draft, K_ADDRESS)) {
      // a line read while the flag was off: the same split the confirm applies to a new vendor
      AddressLineSplitter.Parts parts = AddressLineSplitter.split(draft.getString(K_ADDRESS),
          draft.optString(K_POSTAL_CODE, ""), draft.optString(K_CITY, ""));
      draft.put(K_ADDRESS, parts.street());
      if (!parts.number().isEmpty()) {
        draft.put(K_BUILDING_NUMBER, parts.number());
      }
      if (!parts.detail().isEmpty()) {
        draft.put(K_BUILDING_NAME, parts.detail());
      }
    }
    return draft;
  }

  private static boolean filled(JSONObject object, String key) {
    return object != null && StringUtils.isNotBlank(object.optString(key, ""));
  }
}
