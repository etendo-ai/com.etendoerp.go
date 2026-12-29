/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance with
 * the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License  is  distributed  on  an  "AS IS"
 * basis, WITHOUT WARRANTY OF ANY KIND, either express or implied. See the
 * License for the specific language governing rights and limitations under
 * the License.
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.schemaforge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Restrictions;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.businesspartner.BusinessPartner;

import com.etendoerp.go.mcp.McpToolRouterTestAccess;
import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFField;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * The declared field constraints (ETP-4558) enforced against a real database, on every write
 * channel, with nothing of the validation mocked: the constraints are written to
 * {@code ETGO_SF_FIELD.MCP_CONFIG} in the shape {@code push-to-neo} writes them, read back by the
 * real {@code McpFieldValidationRules}, and judged by the real {@link NeoDeclarativeValidation}
 * where each channel runs it — {@link NeoWritePreflight} for REST single and batch, the MCP router
 * for {@code etendo_create} / {@code etendo_update}.
 *
 * <p>The fixture is {@code contacts/businessPartner} of the shipped specs, written as the F&amp;B
 * test admin. REST writes go through {@link NeoRestTestClient} (the real CRUD dispatch and the real
 * {@code BusinessPartnerHandler}), batches through {@link BatchService#executeBatch}, MCP writes
 * through {@link McpToolRouterTestAccess}. Every test rolls back; a refused write persists nothing,
 * which each refusal checks by counting the partners named with {@link #MARKER}.</p>
 *
 * @covers com.etendoerp.go.schemaforge.NeoDeclarativeValidation
 * @covers com.etendoerp.go.schemaforge.NeoWritePreflight
 * @covers com.etendoerp.go.mcp.McpFieldValidationRules
 * @covers com.etendoerp.go.mcp.McpToolRouter
 * @covers com.etendoerp.go.schemaforge.NeoRequestBodyParser
 */
public class NeoDeclarativeValidationIntegrationTest extends WeldBaseTest {

  private static final String SPEC = "contacts";
  private static final String ENTITY = "businessPartner";
  private static final String MARKER = "DeclarativeValidationIT";
  private static final String FIELDS = "fields";
  private static final String CODE = "code";
  private static final String NAME = "name";
  private static final String EMAIL = "etgoEmail";
  private static final String WEB = "etgoWeb";
  private static final String CREDIT_LIMIT = "creditLimit";
  private static final String DESCRIPTION = "description";
  private static final String VALIDATION_FAILED = "VALIDATION_FAILED";
  /** A value that must never come back in a response. */
  private static final String SECRET_VALUE = "leak-4558-not-an-email";

  /**
   * The constraints of the fixture, as {@code push-to-neo} writes them (one {@code validation}
   * object per field, the contract's canonical key order). {@code creditLimit} carries the
   * {@code maxLength} the contract derives from {@code AD_COLUMN.FIELDLENGTH} of an amount: a
   * storage size the server must not enforce as a count of characters.
   */
  private static final Map<String, String> CONSTRAINTS = Map.of(
      NAME, "{\"validation\":{\"required\":true,\"maxLength\":60}}",
      EMAIL, "{\"validation\":{\"maxLength\":60,\"format\":\"email\"}}",
      WEB, "{\"validation\":{\"maxLength\":60,\"format\":\"url\",\"allowedSchemes\":[\"https\"]}}",
      CREDIT_LIMIT, "{\"validation\":{\"maxLength\":22,\"minimum\":0,\"maximum\":1000000}}",
      DESCRIPTION, "{\"validation\":{\"maxLength\":255,\"enum\":[\"Wholesale\",\"Retail\"]}}");

  private Map<String, SFField> fixtureFields;
  private boolean requestAdminMode;

  @Override
  protected boolean shouldMockServletContext() {
    return true;
  }

  @Before
  public void declareTheConstraints() {
    setTestAdminContext();
    OBContext.setAdminMode();
    requestAdminMode = true;
    BatchService.beginCallerOwnedTransaction();
    ContactSepaMandateIntegrationTest.ensureContactIdentifierSequence();
    SFEntity entity = businessPartnerEntity();
    assumeNotNull("the shipped contacts/businessPartner entity is required", entity);
    fixtureFields = new HashMap<>();
    for (Map.Entry<String, String> constraint : CONSTRAINTS.entrySet()) {
      SFField field = fieldOf(entity, constraint.getKey());
      assumeNotNull("the shipped field is required: " + constraint.getKey(), field);
      field.setMCPConfig(constraint.getValue());
      OBDal.getInstance().save(field);
      fixtureFields.put(constraint.getKey(), field);
    }
    // The save fires McpConfigInvalidationObserver, which drops the entity's cached rules.
    OBDal.getInstance().flush();
  }

  @After
  public void rollBack() {
    try {
      BatchService.endCallerOwnedTransaction();
      OBDal.getInstance().rollbackAndClose();
    } finally {
      // The rollback fires no persistence event: drop what the tests cached of the fixture.
      McpToolRouterTestAccess.invalidateConfigCaches();
      if (requestAdminMode) {
        while (OBContext.getOBContext() != null
            && OBContext.getOBContext().isInAdministratorMode()) {
          OBContext.restorePreviousMode();
        }
        requestAdminMode = false;
      }
    }
  }

  // ── REST single ────────────────────────────────────────────────────────────

  /** POST with a malformed email: a structured, field-addressed 400, and nothing written. */
  @Test
  public void restPostWithAMalformedEmailIsRefusedAndNothingIsWritten() throws Exception {
    NeoResponse response = restCreate(new JSONObject().put(NAME, marked()).put(EMAIL, SECRET_VALUE));

    JSONObject violation = onlyViolation(assertValidationFailed(response), EMAIL);
    assertEquals("INVALID_FORMAT", violation.getString(CODE));
    assertEquals("email", violation.getString("format"));
    assertLeaksNothing(response.getBody().toString());
    assertEquals(0L, countMarkedPartners());
  }

  /** PATCH with a disallowed URL scheme is refused; the record keeps its value. */
  @Test
  public void restPatchWithADisallowedSchemeIsRefusedAndTheRecordIsUnchanged() throws Exception {
    BusinessPartner own = ownPartner();
    String before = own.getEtgoWeb();

    NeoResponse response = NeoRestTestClient.patch(SPEC, ENTITY, own.getId(),
        new JSONObject().put(WEB, "http://example.com"));

    assertEquals("DISALLOWED_SCHEME",
        onlyViolation(assertValidationFailed(response), WEB).getString(CODE));
    OBDal.getInstance().refresh(own);
    assertEquals(before, own.getEtgoWeb());
  }

  /** A value over {@code maxLength}, a number out of range and a value off the enumeration. */
  @Test
  public void lengthRangeAndEnumerationAreEnforcedOnCreate() throws Exception {
    JSONObject fields = assertValidationFailed(restCreate(new JSONObject()
        .put(NAME, marked() + "-" + "x".repeat(60))
        .put(CREDIT_LIMIT, -5)
        .put(DESCRIPTION, "Distributor")));

    assertEquals("TOO_LONG", onlyViolation(fields, NAME).getString(CODE));
    assertEquals("BELOW_MINIMUM", onlyViolation(fields, CREDIT_LIMIT).getString(CODE));
    assertEquals("INVALID_ENUM", onlyViolation(fields, DESCRIPTION).getString(CODE));
    assertEquals(0L, countMarkedPartners());
  }

  /**
   * The contract's {@code maxLength} of an amount column (its storage size, 22) is not enforced:
   * a credit limit written with 24 characters, within range, is accepted, and so are a valid email
   * and an allowed enumeration value. The record is created.
   */
  @Test
  public void validCreatePassesAndAStorageLengthIsNotACharacterLimit() throws Exception {
    NeoResponse response = restCreate(new JSONObject().put(NAME, marked())
        .put(CREDIT_LIMIT, "999999.12345678901234567")
        .put(EMAIL, "ops@example.com")
        .put(DESCRIPTION, "Retail"));

    assertTrue(String.valueOf(response.getBody()), response.getHttpStatus() < 300);
    assertEquals(1L, countMarkedPartners());
  }

  /**
   * {@code required}: a required field sent empty is refused here; one that is omitted is left to
   * the create path, which checks it after the server's own resolution and refuses it there with
   * its own structured 400 before saving. Either way nothing is written.
   */
  @Test
  public void aRequiredFieldSentEmptyOrOmittedIsRefusedBeforeSaving() throws Exception {
    assertEquals("REQUIRED", onlyViolation(assertValidationFailed(
        restCreate(new JSONObject().put(NAME, "  ").put(CREDIT_LIMIT, 1))), NAME).getString(CODE));

    NeoResponse omitted = restCreate(new JSONObject().put(CREDIT_LIMIT, 1).put("customer", true));
    assertEquals(String.valueOf(omitted.getBody()), 400, omitted.getHttpStatus());
    JSONObject error = omitted.getBody().getJSONObject("error");
    assertEquals(MissingRequiredFieldsException.ERROR_CODE, error.getString(CODE));
    assertTrue(error.toString(), error.getJSONArray(FIELDS).toString().contains(NAME));
    assertEquals(0L, countMarkedPartners());
  }

  /** A partial PATCH that omits the required {@code name} is not refused for it. */
  @Test
  public void aPartialPatchDoesNotRequireOmittedFields() throws Exception {
    BusinessPartner own = ownPartner();

    NeoResponse response = NeoRestTestClient.patch(SPEC, ENTITY, own.getId(),
        new JSONObject().put(DESCRIPTION, "Retail"));

    assertTrue(String.valueOf(response.getBody()), response.getHttpStatus() < 300);
    OBDal.getInstance().refresh(own);
    assertEquals("Retail", own.getDescription());
  }

  /** Zero, false and an empty optional value are values, not violations. */
  @Test
  public void zeroFalseAndUnknownFieldsAreNotViolations() throws Exception {
    NeoResponse response = restCreate(new JSONObject().put(NAME, marked())
        .put(CREDIT_LIMIT, 0)
        .put("customer", false)
        .put("vendor", true)
        .put("noSuchField4558", SECRET_VALUE));

    assertTrue(String.valueOf(response.getBody()), response.getHttpStatus() < 300);
    assertFalse(response.getBody().toString().contains(SECRET_VALUE));
  }

  /** An oversized body is refused before it is parsed or validated: a structured 400. */
  @Test
  public void anOversizedRestBodyIsAStructured400() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getContentLengthLong())
        .thenReturn(NeoRequestBodyParser.MAX_JSON_BODY_BYTES + 1L);

    NeoResponse response = NeoRestTestClient.send(SPEC, ENTITY, "POST", null, request);

    assertEquals(400, response.getHttpStatus());
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals(NeoRequestBodyParser.CODE_REQUEST_TOO_LARGE, error.getString(CODE));
    assertLeaksNothing(response.getBody().toString());
    verify(request, never()).getInputStream();
  }

  /** A constraint edited in the window applies to the very next write (no stale cache). */
  @Test
  public void anEditedConstraintAppliesToTheNextWrite() throws Exception {
    JSONObject body = new JSONObject().put(NAME, marked()).put(DESCRIPTION, "Distributor");
    assertValidationFailed(restCreate(body));

    SFField description = fixtureFields.get(DESCRIPTION);
    description.setMCPConfig("{\"validation\":{\"maxLength\":255}}");
    OBDal.getInstance().save(description);
    OBDal.getInstance().flush();

    NeoResponse response = restCreate(body);
    assertTrue(String.valueOf(response.getBody()), response.getHttpStatus() < 300);
  }

  // ── REST batch ─────────────────────────────────────────────────────────────

  /** One invalid create fails the whole batch where it is, and the valid one before it is undone. */
  @Test
  public void aBatchWithOneInvalidCreateFailsAtItAndPersistsNothing() throws Exception {
    JSONArray operations = new JSONArray()
        .put(batchCreate("ok", new JSONObject().put(NAME, marked()).put("customer", true)))
        .put(batchCreate("bad", new JSONObject().put(NAME, marked()).put(EMAIL, SECRET_VALUE)));

    JSONObject result = BatchService.forBatchOnly().executeBatch(operations);

    assertFalse(result.toString(), result.getBoolean(BatchService.FIELD_COMMITTED));
    assertEquals(result.toString(), 1, result.getJSONObject("failedAt").getInt("index"));
    assertEquals(400, result.getJSONObject("error").getInt("status"));
    assertTrue(result.toString(), result.toString().contains(VALIDATION_FAILED));
    assertLeaksNothing(result.toString());
    assertEquals(0L, countMarkedPartners());
  }

  // ── MCP ────────────────────────────────────────────────────────────────────

  /** {@code etendo_create} runs the same check: same code and field map, nothing written. */
  @Test
  public void mcpCreateWithAMalformedEmailIsRefusedLikeRest() throws Exception {
    JSONObject result = McpToolRouterTestAccess.handleCreate(SPEC, new JSONObject()
        .put("entity", ENTITY)
        .put(FIELDS, new JSONObject().put(NAME, marked()).put(EMAIL, SECRET_VALUE)));

    JSONObject envelope = mcpError(result);
    assertEquals(VALIDATION_FAILED, envelope.getString(CODE));
    assertEquals(400, envelope.getInt("status"));
    assertEquals("INVALID_FORMAT", envelope.getJSONObject(FIELDS).getJSONArray(EMAIL)
        .getJSONObject(0).getString(CODE));
    assertLeaksNothing(result.toString());
    assertEquals(0L, countMarkedPartners());
  }

  /** {@code etendo_update} runs it with partial semantics, after its target guard. */
  @Test
  public void mcpUpdateWithADisallowedSchemeIsRefusedAndTheRecordIsUnchanged() throws Exception {
    BusinessPartner own = ownPartner();
    String before = own.getEtgoWeb();

    JSONObject result = McpToolRouterTestAccess.handleUpdate(SPEC, new JSONObject()
        .put("entity", ENTITY).put("id", own.getId())
        .put(FIELDS, new JSONObject().put(WEB, "ftp://example.com"))
        .put("updated", NeoRestTestClient.readUpdated(SPEC, ENTITY, own.getId())));

    JSONObject envelope = mcpError(result);
    assertEquals(VALIDATION_FAILED, envelope.getString(CODE));
    assertEquals("DISALLOWED_SCHEME", envelope.getJSONObject(FIELDS).getJSONArray(WEB)
        .getJSONObject(0).getString(CODE));
    OBDal.getInstance().refresh(own);
    assertEquals(before, own.getEtgoWeb());
  }

  // ── helpers ────────────────────────────────────────────────────────────────

  private static NeoResponse restCreate(JSONObject body) throws Exception {
    return NeoRestTestClient.send(SPEC, ENTITY, "POST", null, body);
  }

  private static JSONObject batchCreate(String id, JSONObject body) throws Exception {
    return new JSONObject().put("id", id).put("spec", SPEC).put("entity", ENTITY).put("body", body);
  }

  private static String marked() {
    return MARKER + " " + System.nanoTime();
  }

  /** Asserts the stable refusal and returns its field map. */
  private static JSONObject assertValidationFailed(NeoResponse response) throws Exception {
    assertNotNull(response);
    assertEquals(String.valueOf(response.getBody()), 400, response.getHttpStatus());
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals(VALIDATION_FAILED, error.getString(CODE));
    return error.getJSONObject(FIELDS);
  }

  /** The one violation of {@code field}: the same code is never reported twice. */
  private static JSONObject onlyViolation(JSONObject fields, String field) throws Exception {
    JSONArray violations = fields.getJSONArray(field);
    assertEquals(fields.toString(), 1, violations.length());
    return violations.getJSONObject(0);
  }

  /** The MCP error envelope of a tool result, which must be an error. */
  private static JSONObject mcpError(JSONObject result) throws Exception {
    assertTrue(result.toString(), result.optBoolean("isError", false));
    return new JSONObject(result.getJSONArray("content").getJSONObject(0).getString("text"));
  }

  /** No value, SQL, stack trace or internal class name in what the caller reads. */
  private static void assertLeaksNothing(String answer) {
    assertFalse(answer, answer.contains(SECRET_VALUE));
    assertFalse(answer, answer.toLowerCase().contains("sql"));
    assertFalse(answer, answer.contains("Exception"));
    assertFalse(answer, answer.contains("com.etendoerp"));
    assertFalse(answer, answer.contains("\tat "));
  }

  private static SFEntity businessPartnerEntity() {
    SFSpec spec = NeoServletSupport.findSpec(SPEC);
    if (spec == null) {
      return null;
    }
    OBCriteria<SFEntity> criteria = OBDal.getInstance().createCriteria(SFEntity.class);
    criteria.add(Restrictions.eq(SFEntity.PROPERTY_ETGOSFSPEC + ".id", spec.getId()));
    criteria.add(Restrictions.eq(SFEntity.PROPERTY_NAME, ENTITY));
    criteria.setMaxResults(1);
    List<SFEntity> rows = criteria.list();
    return rows.isEmpty() ? null : rows.get(0);
  }

  private static SFField fieldOf(SFEntity entity, String apiKey) {
    OBCriteria<SFField> criteria = OBDal.getInstance().createCriteria(SFField.class);
    criteria.add(Restrictions.eq(SFField.PROPERTY_ETGOSFENTITY + ".id", entity.getId()));
    criteria.add(Restrictions.eq(SFField.PROPERTY_JAVAQUALIFIER, apiKey));
    criteria.setMaxResults(1);
    List<SFField> rows = criteria.list();
    return rows.isEmpty() ? null : rows.get(0);
  }

  /** A partner of the caller's own client, the target of the update cases. */
  private static BusinessPartner ownPartner() {
    OBCriteria<BusinessPartner> criteria = OBDal.getInstance()
        .createCriteria(BusinessPartner.class);
    criteria.add(Restrictions.eq(BusinessPartner.PROPERTY_CLIENT + ".id",
        OBContext.getOBContext().getCurrentClient().getId()));
    criteria.add(Restrictions.isNotNull(BusinessPartner.PROPERTY_NAME));
    criteria.setMaxResults(1);
    List<BusinessPartner> rows = criteria.list();
    assumeNotNull("the sample client has no business partner", rows.isEmpty() ? null : rows.get(0));
    BusinessPartner partner = rows.get(0);
    assertNotEquals(MARKER, partner.getName());
    return partner;
  }

  private static long countMarkedPartners() {
    OBContext.setAdminMode(true);
    try {
      OBDal.getInstance().flush();
      OBCriteria<BusinessPartner> criteria = OBDal.getInstance()
          .createCriteria(BusinessPartner.class);
      criteria.setFilterOnReadableClients(false);
      criteria.setFilterOnReadableOrganization(false);
      criteria.setFilterOnActive(false);
      criteria.add(Restrictions.like(BusinessPartner.PROPERTY_NAME, MARKER + "%"));
      return criteria.count();
    } finally {
      OBContext.restorePreviousMode();
    }
  }
}
