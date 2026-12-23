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

package com.etendoerp.go.schemaforge.email;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mockStatic;

import java.util.Optional;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.mockito.MockedStatic;

import com.etendoerp.go.common.ConfigPropertyReader;

/**
 * Unit tests for the per-environment throttle ceilings of the document-send family (ETP-5003).
 *
 * @covers com.etendoerp.go.schemaforge.email.DefaultDocumentSendEmailContract
 */
public class DocumentEmailThrottleConfigTest {

  private static final String PROP = DefaultDocumentSendEmailContract.PROP_MAX_PER_RECORD;
  private static final String ENV = DefaultDocumentSendEmailContract.ENV_MAX_PER_RECORD;

  @After
  public void clearOverride() {
    System.clearProperty(PROP);
  }

  @Test
  public void usesTheProductionCeilingWhenNothingOverridesIt() {
    // The reader is stubbed rather than trusted to come back empty. A developer machine
    // legitimately carries these ceilings in gradle.properties — that is the entire point of the
    // feature — so reading the real configuration would assert against whatever that developer
    // happens to have configured, and the test would fail on exactly the machines that use it.
    try (MockedStatic<ConfigPropertyReader> reader = mockStatic(ConfigPropertyReader.class)) {
      reader.when(() -> ConfigPropertyReader.readConfigValue(PROP, ENV, null)).thenReturn(null);

      assertEquals(DefaultDocumentSendEmailContract.DEFAULT_MAX_PER_RECORD,
          DefaultDocumentSendEmailContract.maxAttempts(PROP, ENV,
              DefaultDocumentSendEmailContract.DEFAULT_MAX_PER_RECORD));
    }
  }

  @Test
  public void honoursAConfiguredCeiling() {
    System.setProperty(PROP, "500");

    assertEquals(500, DefaultDocumentSendEmailContract.maxAttempts(PROP, ENV,
        DefaultDocumentSendEmailContract.DEFAULT_MAX_PER_RECORD));
  }

  @Test
  public void toleratesSurroundingWhitespace() {
    System.setProperty(PROP, "  42  ");

    assertEquals(42, DefaultDocumentSendEmailContract.maxAttempts(PROP, ENV,
        DefaultDocumentSendEmailContract.DEFAULT_MAX_PER_RECORD));
  }

  @Test
  public void ignoresAnOverrideThatWouldTightenTheLimitToNothing() {
    // A typo parsing as 0 or a negative would clamp to one attempt per hour inside
    // EmailThrottleRule and read as the email system being broken, so it is refused.
    System.setProperty(PROP, "0");
    assertEquals(3, DefaultDocumentSendEmailContract.maxAttempts(PROP, ENV, 3));

    System.setProperty(PROP, "-5");
    assertEquals(3, DefaultDocumentSendEmailContract.maxAttempts(PROP, ENV, 3));
  }

  @Test
  public void ignoresANonNumericOverride() {
    System.setProperty(PROP, "muchos");

    assertEquals(3, DefaultDocumentSendEmailContract.maxAttempts(PROP, ENV, 3));
  }

  private static EmailThrottleRule dailyTenantRule(EmailDeliveryPolicy policy) {
    return policy.getThrottleRules().stream()
        .filter(r -> EmailThrottleRule.SCOPE_TENANT.equals(r.getScope())
            && r.getWindowSeconds() == 86400)
        .findFirst().orElse(null);
  }

  private static EmailDeliveryPolicy policyFor(boolean trial) {
    DefaultDocumentSendEmailContract contract = new DefaultDocumentSendEmailContract(
        "throttle-test", "Sales Order",
        recordId -> Optional.of(new EmailDocumentRecord("Acme", "a@x.com", "order-1",
            "SO-1", "1.00 USD", "https://app.example.test/doc/order-1", "tenant-1")));
    contract.trialRestriction = new TrialRecipientRestriction() {
      @Override
      boolean isRestricted(String clientId) {
        return trial;
      }
    };
    JSONObject body = new JSONObject();
    try {
      body.put(EmailContractCommandSupport.FIELD_RECORD_ID, "order-1");
    } catch (JSONException e) {
      throw new AssertionError(e);
    }
    return contract.deliveryPolicy(new EmailContractCommand("throttle-test", body),
        EmailRecipientResolution.serverResolved("a@x.com"), null);
  }

  @Test
  public void trialTenantHasADailyCeilingOnTopOfTheHourlyOnes() {
    try (MockedStatic<ConfigPropertyReader> reader = mockStatic(ConfigPropertyReader.class)) {
      reader.when(() -> ConfigPropertyReader.readConfigValue(
          DefaultDocumentSendEmailContract.PROP_MAX_PER_TENANT_FREE_DAILY,
          DefaultDocumentSendEmailContract.ENV_MAX_PER_TENANT_FREE_DAILY, null)).thenReturn(null);

      EmailThrottleRule daily = dailyTenantRule(policyFor(true));

      assertEquals(DefaultDocumentSendEmailContract.DEFAULT_MAX_PER_TENANT_FREE_DAILY,
          daily.getMaxAttempts());
    }
  }

  @Test
  public void trialDailyCeilingHonoursAnOverride() {
    String prop = DefaultDocumentSendEmailContract.PROP_MAX_PER_TENANT_FREE_DAILY;
    System.setProperty(prop, "2");
    try {
      assertEquals(2, dailyTenantRule(policyFor(true)).getMaxAttempts());
    } finally {
      System.clearProperty(prop);
    }
  }

  @Test
  public void payingTenantHasNoDailyCeiling() {
    assertNull(dailyTenantRule(policyFor(false)));
  }
}
