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
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.portal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import org.junit.Test;

import com.etendoerp.go.schemaforge.email.BusinessPartnerContactEmails;

/**
 * Unit tests for {@link PortalRenewalRecipients}: which of an expired portal link's To and CC a
 * renewal may go to, given the customer's current addresses (its own email and its active contact
 * persons'). Pure: real {@link PortalLink} values, no mocks.
 *
 * @covers com.etendoerp.go.portal.PortalRenewalRecipients
 * @covers com.etendoerp.go.schemaforge.email.BusinessPartnerContactEmails
 */
public class PortalRenewalRecipientsTest {

  private static final String BILLING = "billing@customer.test";
  private static final String AP = "ap@customer.test";
  private static final String BOSS = "boss@customer.test";
  private static final String STRANGER = "someone@else.test";
  /** Stored as the customer's, but not an address: never qualifies. */
  private static final String MALFORMED = "not-an-address";

  private static final List<String> NONE = Collections.emptyList();

  @Test
  public void keepsOnlyTheCustomersOwnAddressesInTheirRole() {
    // Columns: link To, link CC (both as stored, comma-joined), the customer's addresses now,
    // expected To, expected CC, expected partial.
    Object[][] cases = {
        // Every recipient is the customer's: the renewal goes to all of them.
        { BILLING + "," + AP, BOSS, Arrays.asList(BILLING, AP, BOSS),
            Arrays.asList(BILLING, AP), Collections.singletonList(BOSS), false },
        // A To that is no longer the customer's is left out.
        { BILLING + "," + STRANGER, null, Collections.singletonList(BILLING),
            Collections.singletonList(BILLING), NONE, true },
        // A qualifying To and a qualifying CC each keep their role.
        { BILLING + "," + STRANGER, BOSS, Arrays.asList(BILLING, BOSS),
            Collections.singletonList(BILLING), Collections.singletonList(BOSS), true },
        // No To qualifies: the qualifying CC becomes the To, and the CC is left empty.
        { STRANGER, BOSS, Collections.singletonList(BOSS),
            Collections.singletonList(BOSS), NONE, true },
        // Compared trimmed and case-insensitively; the link's own spelling is what is kept.
        { " Billing@Customer.TEST ", null, Collections.singletonList("  BILLING@customer.test "),
            Collections.singletonList("Billing@Customer.TEST"), NONE, false },
        // A stored customer field holding several addresses: each one counts on its own,
        // whether separated by semicolons, commas or blanks.
        { BILLING + "," + AP, BOSS,
            Arrays.asList(BILLING + "; AP@CUSTOMER.TEST", "other@x.test," + BOSS + " z@y.test"),
            Arrays.asList(BILLING, AP), Collections.singletonList(BOSS), false },
        // A malformed To does not qualify even when stored as the customer's: the valid CC is
        // promoted to To.
        { MALFORMED, BOSS, Arrays.asList(MALFORMED, BOSS),
            Collections.singletonList(BOSS), NONE, true },
        // Each address is kept once, counted on distinct addresses so never partial: the same
        // address twice in To...
        { BILLING + "," + BILLING, null, Collections.singletonList(BILLING),
            Collections.singletonList(BILLING), NONE, false },
        // ...in To and CC with another case: To wins, with its first spelling...
        { "Billing@Customer.test", BILLING, Collections.singletonList(BILLING),
            Collections.singletonList("Billing@Customer.test"), NONE, false },
        // ...or both at once.
        { BILLING + "," + BILLING, "Billing@Customer.test", Collections.singletonList(BILLING),
            Collections.singletonList(BILLING), NONE, false },
    };
    for (Object[] c : cases) {
      String label = Arrays.toString(c);
      @SuppressWarnings("unchecked")
      List<String> customerEmails = (List<String>) c[2];

      PortalRenewalRecipients recipients = PortalRenewalRecipients.of(
          link((String) c[0], (String) c[1]), customerEmails);

      assertEquals(label, c[3], recipients.getTo());
      assertEquals(label, c[4], recipients.getCc());
      assertFalse(label, recipients.isEmpty());
      assertEquals(label, c[5], recipients.isPartial());
    }
  }

  @Test
  public void withNoQualifyingAddressTheLinkIsNotRenewable() {
    PortalLink link = link(BILLING, BOSS);
    // Columns: label, link, the customer's addresses now.
    Object[][] cases = {
        { "only other people's addresses", link, Collections.singletonList(STRANGER) },
        { "no addresses", link, NONE },
        { "null addresses", link, null },
        { "blank and null addresses", link, Arrays.asList(null, " ", "") },
        { "only malformed qualifying addresses", link(MALFORMED, MALFORMED + "-cc"),
            Arrays.asList(MALFORMED, MALFORMED + "-cc") },
        { "no link", null, Collections.singletonList(BILLING) },
    };
    for (Object[] c : cases) {
      @SuppressWarnings("unchecked")
      List<String> customerEmails = (List<String>) c[2];

      PortalRenewalRecipients recipients = PortalRenewalRecipients.of((PortalLink) c[1],
          customerEmails);

      assertTrue((String) c[0], recipients.isEmpty());
      assertTrue((String) c[0], recipients.getTo().isEmpty());
      assertTrue((String) c[0], recipients.getCc().isEmpty());
      assertFalse("an empty renewal is never reported as partial: " + c[0],
          recipients.isPartial());
    }
  }

  private static PortalLink link(String to, String cc) {
    return new PortalLink("LINK-1", "CLIENT-1", "Acme", "ORG-1", "BP-1", "Customer SL",
        PortalDocumentKind.INVOICE, "INV-1", PortalLink.ORIGIN_SEND, null, "LINK-1",
        "sales-invoice-send", to, cc, "es_ES", null, null, true, false);
  }

  @Test
  public void comparableKeysSplitTrimAndLowerCaseEveryStoredAddress() {
    assertEquals(new HashSet<>(Arrays.asList("a@x.com", "b@x.com", "c@x.com")),
        BusinessPartnerContactEmails.comparableKeys(
            Arrays.asList(" A@X.com; b@x.com", "C@x.COM,\tc@x.com")));
  }

  @Test
  public void comparableKeysIgnoreBlankAndNullInput() {
    assertTrue(BusinessPartnerContactEmails.comparableKeys(null).isEmpty());
    assertTrue(BusinessPartnerContactEmails.comparableKeys(Arrays.asList(null, "", "  ; ,"))
        .isEmpty());
    assertEquals("", BusinessPartnerContactEmails.key(null));
  }
}
