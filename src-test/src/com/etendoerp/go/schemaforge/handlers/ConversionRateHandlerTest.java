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
package com.etendoerp.go.schemaforge.handlers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.codehaus.jettison.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.currency.ConversionRate;
import org.openbravo.model.common.currency.Currency;

import com.etendoerp.go.schemaforge.CurrencyConversionKpiTelemetry;
import com.etendoerp.go.schemaforge.CurrencyConversionV2Flag;
import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoEndpointType;
import com.etendoerp.go.schemaforge.NeoResponse;
import com.etendoerp.go.schemaforge.util.NeoActionContract;

/**
 * Unit tests for {@link ConversionRateHandler#refusalForReadOnlyTarget}: the delete of a row the
 * tenant can read but not delete — a System rate — refused by the CRUD guard before the
 * customization runs (ETP-6365). A downloaded one is worded as the synced lock (409
 * {@code ETGO_ConvRateSyncedLocked}); any other keeps the guard's 404 ({@code null}). The store is
 * a mock; OBContext/OBDal are mocked statically so the message text falls back to the catalogue.
 *
 * <p>Also the {@code currency-conversion-v2} gate (seam {@code featureEnabled()}): off, the write
 * actions, their preview and a delete answer 403 {@code feature_disabled} before the store is read
 * and the MCP only sees the read actions; reads are never gated. The flag's own per-account
 * evaluation is covered by {@code AccountTargetedFlagTest}.
 *
 * <p>Also the overlap refusal (QA CP-13): its instants travel structured, with the server zone, and
 * its text names that zone. And the agent hint of the currency refusals: their text names the
 * window's buttons, the hint names the action to call.
 *
 * <p>Also the suggested start of the overlap (QA pass 3): the first minute a create accepts, not
 * the bound it must be later than; and the window name the MCP advertises, flag on only.
 *
 * <p>Also the Currency Conversion KPI hook of {@link ConversionRateWriteActions#run}: only a
 * successful {@code createManualCurrency} is counted, once, with its tenant and ISO code; a new
 * rate, a rate change (proposed or confirmed), a preview and a refused create are not.
 *
 * @covers com.etendoerp.go.schemaforge.handlers.ConversionRateHandler
 * @covers com.etendoerp.go.schemaforge.handlers.ConversionRateRefusal
 * @covers com.etendoerp.go.schemaforge.handlers.ConversionRateWriteActions
 * @covers com.etendoerp.go.schemaforge.handlers.ConversionRateRules
 */
public class ConversionRateHandlerTest {

  private static final String ID = "rate-1";

  private MockedStatic<OBContext> obContext;
  private MockedStatic<OBDal> obDal;
  private ConversionRateStore store;
  private ConversionRateHandler handler;

  @Before
  public void setUp() {
    obContext = Mockito.mockStatic(OBContext.class);
    obDal = Mockito.mockStatic(OBDal.class);
    store = mock(ConversionRateStore.class);
    handler = spy(new ConversionRateHandler());
    doReturn(store).when(handler).store();
    doReturn(true).when(handler).featureEnabled();
  }

  @After
  public void tearDown() {
    obDal.close();
    obContext.close();
  }

  private static NeoContext delete(String recordId) {
    return NeoContext.builder().httpMethod("DELETE").recordId(recordId).build();
  }

  private ConversionRate systemRow(boolean synced) {
    Client system = mock(Client.class);
    when(system.getId()).thenReturn("0");
    ConversionRate row = mock(ConversionRate.class);
    when(row.getClient()).thenReturn(system);
    when(store.readableRate(ID)).thenReturn(row);
    when(store.isSynced(row)).thenReturn(synced);
    when(store.isOwn(row)).thenReturn(false);
    return row;
  }

  @Test
  public void aDownloadedSystemRateIsAnsweredWithTheSyncedLock() throws Exception {
    systemRow(true);

    NeoResponse refusal = handler.refusalForReadOnlyTarget(delete(ID));

    assertEquals(409, refusal.getHttpStatus());
    assertEquals(ConversionRateRefusal.SYNCED_LOCKED, refusal.getBody().getJSONObject("error")
        .getJSONArray("messageKeys").getString(0));
    // Admin mode is entered and left; resolving the refusal's message enters it once more.
    obContext.verify(() -> OBContext.setAdminMode(true), atLeastOnce());
    obContext.verify(OBContext::restorePreviousMode, atLeastOnce());
  }

  @Test
  public void aManualSystemRateKeepsTheGuardsNotFound() {
    systemRow(false);

    assertNull(handler.refusalForReadOnlyTarget(delete(ID)));
    obContext.verify(OBContext::restorePreviousMode);
  }

  @Test
  public void noRecordIdAsksNothing() {
    assertNull(handler.refusalForReadOnlyTarget(delete("  ")));
    assertNull(handler.refusalForReadOnlyTarget(null));
    verify(store, never()).readableRate(Mockito.anyString());
  }

  // ── currency-conversion-v2 gate (ETP-6365) ─────────────────────────────────

  private static NeoContext action(String name) {
    return NeoContext.builder().endpointType(NeoEndpointType.ACTION).fieldName(name)
        .httpMethod("POST").recordId("new").build();
  }

  private static void assertFeatureDisabled(NeoResponse response) throws Exception {
    assertEquals(403, response.getHttpStatus());
    assertEquals(CurrencyConversionV2Flag.CODE_FEATURE_DISABLED,
        response.getBody().getJSONObject("error").getString("code"));
    assertEquals(CurrencyConversionV2Flag.MSG_DISABLED,
        response.getBody().getJSONObject("error").getJSONArray("messageKeys").getString(0));
  }

  @Test
  public void flagOffRefusesEveryWriteBeforeReadingTheStore() throws Exception {
    doReturn(false).when(handler).featureEnabled();

    for (String name : new String[] { ConversionRateWriteActions.CREATE_CURRENCY,
        ConversionRateWriteActions.CREATE_RATE, ConversionRateWriteActions.UPDATE_RATE,
        ConversionRateActions.PREVIEW_MANUAL_RATE }) {
      assertFeatureDisabled(handler.handle(action(name)));
    }
    assertFeatureDisabled(handler.handle(delete(ID)));
    assertFeatureDisabled(handler.refusalForReadOnlyTarget(delete(ID)));
    verify(store, never()).readableRate(Mockito.anyString());
  }

  @Test
  public void flagOffKeepsTheReadsAndDeclaresOnlyThemToTheMcp() {
    doReturn(false).when(handler).featureEnabled();

    assertNull(handler.handle(NeoContext.builder().httpMethod("GET").build()));
    assertTrue(handler.actionContracts().containsKey(ConversionRateActions.SERVER_CLOCK));
    assertTrue(handler.actionContracts().containsKey(ConversionRateActions.CURRENT_RATES));
    assertFalse(handler.actionContracts().containsKey(ConversionRateWriteActions.CREATE_RATE));
    assertFalse(handler.actionContracts().containsKey(ConversionRateWriteActions.UPDATE_RATE));
    assertFalse(handler.actionContracts().containsKey(ConversionRateActions.PREVIEW_MANUAL_RATE));
    assertEquals(Set.of(), declaredCreateRoutes());
  }

  /** The actions etendo_schema names as the way to create a rate (the entity has POST off). */
  private Set<String> declaredCreateRoutes() {
    return handler.actionContracts().values().stream()
        .filter(NeoActionContract::isCreateRoute)
        .map(NeoActionContract::getName)
        .collect(Collectors.toSet());
  }

  @Test
  public void flagOnDeclaresEveryAction() {
    assertEquals(ConversionRateActions.CONTRACTS, handler.actionContracts());
    // updateManualRate changes an existing rate, so it is not one of them.
    assertEquals(Set.of("createManualCurrency", "createManualRate", "previewManualRate"),
        declaredCreateRoutes());
  }

  // ── overlap refusal: instants structured, zone named (QA CP-13) ────────────

  @Test
  public void anOverlapCarriesItsInstantsAndTheServerZone() throws Exception {
    ConversionRateRules.Range closed = new ConversionRateRules.Range("f", "i",
        LocalDateTime.of(2026, 11, 26, 12, 0), LocalDateTime.of(2026, 11, 27, 8, 29), false);

    NeoResponse response = ConversionRateRefusal.overlapOf("EUR", "CHF", closed,
        LocalDateTime.of(2026, 11, 27, 8, 30), ZoneId.of("UTC")).toResponse();

    JSONObject error = response.getBody().getJSONObject("error");
    JSONObject details = error.getJSONObject("details");
    assertEquals(409, response.getHttpStatus());
    assertEquals("validFromDate", error.getString("field"));
    assertEquals("2026-11-26T12:00:00", details.getString("conflictFrom"));
    assertEquals("2026-11-27T08:29:00", details.getString("conflictTo"));
    assertFalse(details.getBoolean("conflictOpen"));
    assertEquals("2026-11-27T08:30:00", details.getString("suggestedFrom"));
    assertEquals("UTC", details.getString("timeZone"));
    assertTrue(error.getString("message"), error.getString("message").contains("(UTC)"));
  }

  @Test
  public void anOverlapWithAnOpenRangeHasNoEndAndKeepsTheFieldOnACopy() throws Exception {
    ConversionRateRules.Range open = new ConversionRateRules.Range("f", "i",
        LocalDateTime.of(2026, 11, 26, 12, 0), null, false);

    ConversionRateRefusal refusal = ConversionRateRefusal.overlapOf("EUR", "CHF", open,
        LocalDateTime.of(2026, 11, 26, 12, 0), ZoneId.of("America/Argentina/Cordoba"))
        .on("validFromDate");

    JSONObject details = refusal.detailsJson();
    assertTrue(details.isNull("conflictTo"));
    assertTrue(details.getBoolean("conflictOpen"));
    assertEquals("America/Argentina/Cordoba", details.getString("timeZone"));
    assertNull(ConversionRateRefusal.badRequest(ConversionRateRefusal.INVALID_RATE).detailsJson());
  }

  // ── suggestedFrom: the earliest VALID start, not the bound (QA pass 3) ─────

  @Test
  public void theSuggestedStartIsTheFirstMinuteACreateAccepts() {
    LocalDateTime refused = LocalDateTime.of(2026, 11, 26, 12, 0);
    ConversionRateRules.Range open = new ConversionRateRules.Range("f", "i", refused, null, false);
    ConversionRateRules.Range openWithSeconds = new ConversionRateRules.Range("f", "i",
        LocalDateTime.of(2026, 11, 26, 12, 0, 30), null, false);
    ConversionRateRules.Range closed = new ConversionRateRules.Range("f", "i",
        LocalDateTime.of(2026, 11, 26, 12, 0), LocalDateTime.of(2026, 11, 27, 8, 29), false);
    ConversionRateRules.Range closedAtDayEnd = new ConversionRateRules.Range("f", "i",
        LocalDateTime.of(2026, 11, 26, 0, 0), LocalDateTime.of(2026, 11, 26, 23, 59, 59), false);
    Object[][] cases = {
        { open, LocalDateTime.of(2026, 11, 26, 12, 1) },
        { openWithSeconds, LocalDateTime.of(2026, 11, 26, 12, 2) },
        { closed, LocalDateTime.of(2026, 11, 27, 8, 30) },
        { closedAtDayEnd, LocalDateTime.of(2026, 11, 27, 0, 0) },
    };
    for (Object[] c : cases) {
      List<ConversionRateRules.Range> ranges =
          List.of((ConversionRateRules.Range) c[0]);
      LocalDateTime suggested = ConversionRateRules.suggestedStart(ranges, refused);

      assertEquals(c[1], suggested);
      assertNull("the suggestion is accepted", ConversionRateRules.planCreate(ranges, suggested)
          .conflict());
      assertTrue("one minute earlier is still refused", ConversionRateRules
          .planCreate(ranges, suggested.minusMinutes(1)).conflict() != null);
    }
    assertNull(ConversionRateRules.suggestedStart(List.of(), refused));
  }

  @Test
  public void theOverlapTextOffersTheSuggestionAsTheFirstValidStart() throws Exception {
    String message = ConversionRateRefusal.overlapOf("EUR", "CHF", null,
        LocalDateTime.of(2026, 11, 26, 12, 1), ZoneId.of("UTC")).toResponse().getBody()
        .getJSONObject("error").getString("message");

    assertTrue(message, message.contains("on or after 26/11/2026 12:01")
        || message.contains("a partir del 26/11/2026 12:01"));
  }

  // ── MCP windowName: the flag's name, as the SPA shows it (QA pass 3) ──────

  @Test
  public void theWindowIsNamedCurrencyConversionOnlyWithTheFlagOn() {
    String name = handler.windowDisplayName().orElse(null);
    assertTrue(name, "Currency Conversion".equals(name) || "Conversión de divisas".equals(name));

    doReturn(false).when(handler).featureEnabled();
    assertFalse(handler.windowDisplayName().isPresent());
  }

  // ── agent hint: the action to call, not the window's button ────────────────

  @Test
  public void theCurrencyRefusalsHintTheActionToCall() throws Exception {
    Object[][] cases = {
        { ConversionRateRefusal.CURRENCY_HAS_RATES, ConversionRateWriteActions.CREATE_RATE },
        { ConversionRateRefusal.CURRENCY_NO_RATES, ConversionRateWriteActions.CREATE_CURRENCY },
    };
    for (Object[] c : cases) {
      ConversionRateRefusal refusal = ConversionRateRefusal.conflict((String) c[0], "CHF")
          .on("toCurrency");

      JSONObject error = refusal.toResponse().getBody().getJSONObject("error");
      String hint = error.getString("hint");
      assertTrue(hint, hint.contains((String) c[1]));
      assertTrue(hint, hint.contains("CHF"));
      assertEquals(c[0], error.getJSONArray("messageKeys").getString(0));
      assertEquals(hint, refusal.hint());
    }
  }

  @Test
  public void aRefusalThatNamesNoButtonHasNoHint() throws Exception {
    ConversionRateRefusal refusal =
        ConversionRateRefusal.badRequest(ConversionRateRefusal.INVALID_RATE);

    assertNull(refusal.hint());
    assertFalse(refusal.toResponse().getBody().getJSONObject("error").has("hint"));
  }

  // ── Currency Conversion KPI: only a successful "Nueva divisa" counts (ETP-6365) ──

  /** A written rate: its tenant ({@code null} = none on the row) and its target ISO code. */
  private static ConversionRate writtenRate(String clientId, String toIso) {
    ConversionRate forward = mock(ConversionRate.class);
    if (clientId != null) {
      Client client = mock(Client.class);
      when(client.getId()).thenReturn(clientId);
      when(forward.getClient()).thenReturn(client);
    }
    if (toIso != null) {
      Currency to = mock(Currency.class);
      when(to.getISOCode()).thenReturn(toIso);
      when(forward.getToCurrency()).thenReturn(to);
    }
    return forward;
  }

  /** A writer whose create and rate change all write {@code forward}. */
  private static ConversionRateWrites writesProducing(ConversionRate forward) {
    ConversionRateWrites writes = mock(ConversionRateWrites.class); // parse and plan answer null
    when(writes.applyCreate(any())).thenReturn(forward);
    when(writes.writableRate(any())).thenReturn(forward);
    when(writes.applyRateChange(any())).thenReturn(forward);
    return writes;
  }

  @Test
  public void aNewManualCurrencyIsCountedOnceWithItsTenantAndIsoCode() throws Exception {
    // the row's tenant, else the request's; no target currency reaches the KPI as null
    Object[][] cases = {
        { "CLIENT-ROW", "CHF", "CLIENT-ROW", "CHF" },
        { null, null, "CLIENT-REQUEST", null },
    };
    when(store.currentClientId()).thenReturn("CLIENT-REQUEST");
    for (Object[] c : cases) {
      ConversionRateWrites writes = writesProducing(writtenRate((String) c[0], (String) c[1]));
      try (MockedStatic<ConversionRateResponses> responses =
          Mockito.mockStatic(ConversionRateResponses.class);
          MockedStatic<CurrencyConversionKpiTelemetry> kpi =
              Mockito.mockStatic(CurrencyConversionKpiTelemetry.class)) {
        responses.when(() -> ConversionRateResponses.recordJson(any(), any()))
            .thenReturn(new JSONObject());

        NeoResponse created = ConversionRateWriteActions.run(
            ConversionRateWriteActions.CREATE_CURRENCY, "_", new JSONObject(), store, writes);

        assertEquals(200, created.getHttpStatus());
        kpi.verify(() -> CurrencyConversionKpiTelemetry.manualCurrencyCreated((String) c[2],
            (String) c[3]), Mockito.times(1));
      }
    }
  }

  @Test
  public void aNewRateARateChangeAPreviewAndARefusalAreNeverCounted() throws Exception {
    Currency eur = mock(Currency.class);
    when(eur.getISOCode()).thenReturn("EUR");
    Currency chf = mock(Currency.class);
    when(chf.getISOCode()).thenReturn("CHF");
    ConversionRateWrites.RateChange change = new ConversionRateWrites.RateChange(
        new ConversionRateRules.Range("f", "i", LocalDateTime.of(2026, 11, 1, 0, 0), null, false),
        eur, chf, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, new BigDecimal("0.1"));
    ConversionRateWrites writes = writesProducing(writtenRate("CLIENT-ROW", "CHF"));
    when(writes.planRateChange(any(), any())).thenReturn(change);
    ConversionRateWrites refusing = mock(ConversionRateWrites.class);
    when(refusing.parseCreate(any(), any())).thenThrow(ConversionRateRefusal.conflict(
        ConversionRateRefusal.CURRENCY_HAS_RATES, "CHF"));

    try (MockedStatic<ConversionRateResponses> responses =
        Mockito.mockStatic(ConversionRateResponses.class);
        MockedStatic<CurrencyConversionKpiTelemetry> kpi =
            Mockito.mockStatic(CurrencyConversionKpiTelemetry.class)) {
      responses.when(() -> ConversionRateResponses.recordJson(any(), any()))
          .thenReturn(new JSONObject());

      assertEquals(200, ConversionRateWriteActions.run(ConversionRateWriteActions.CREATE_RATE,
          "_", new JSONObject(), store, writes).getHttpStatus());
      assertEquals(200, ConversionRateWriteActions.run(ConversionRateWriteActions.UPDATE_RATE,
          ID, new JSONObject().put(ConversionRateWriteActions.P_CONFIRM, true), store, writes)
          .getHttpStatus());
      JSONObject proposed = ConversionRateWriteActions.run(ConversionRateWriteActions.UPDATE_RATE,
          ID, new JSONObject(), store, writes).getBody().getJSONObject("response")
          .getJSONObject("data");
      assertFalse(proposed.getBoolean("saved"));
      JSONObject preview = ConversionRateActions.preview(new JSONObject(), store);
      assertEquals(ConversionRateRefusal.NO_ORG_CURRENCY, preview.getString("errorKey"));
      assertThrows(ConversionRateRefusal.class, () -> ConversionRateWriteActions.run(
          ConversionRateWriteActions.CREATE_CURRENCY, "_", new JSONObject(), store, refusing));

      kpi.verifyNoInteractions();
    }
  }
}
