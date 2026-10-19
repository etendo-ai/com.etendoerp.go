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

/**
 * Customization of contacts/vendorCreditor (ETP-5673): drops the non-column
 * {@code ismulticurrencyenabled} key that core's Payment Method callout returns for
 * {@code pOPaymentMethod} ({@code PO_Paymentmethod_ID}), so the form does not stay dirty after a
 * save.
 * The behaviour lives once, in {@link ContactsCalloutSupport}; {@link BusinessPartnerHandler}
 * applies the same strip for {@code contacts/businessPartner}.
 *
 * <p><b>Binding.</b> {@link NeoExtension} only — the entity has no {@code Java_Qualifier} and no
 * {@code @Named} is needed. Every other surface falls through to the default service.
 */
@NeoExtension(spec = "contacts", entity = "vendorCreditor")
public class ContactsVendorCreditorHandler implements NeoHandler {

  @Override
  public NeoResponse handle(NeoContext context) {
    return null;
  }

  @Override
  public NeoResponse afterHandle(NeoContext context) {
    if (context == null || context.getEndpointType() != NeoEndpointType.CALLOUT) {
      return null;
    }
    return ContactsCalloutSupport.stripNonColumnCalloutKeys(context);
  }
}
