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

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.Session;
import org.hibernate.jdbc.ReturningWork;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.erpCommon.utility.OBCurrencyUtils;
import org.openbravo.erpCommon.utility.OBMessageUtils;
import org.openbravo.model.common.currency.Currency;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.ad.access.User;
import org.openbravo.model.ad.system.Client;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.OcrLookups;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Address;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.AddressState;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicate;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Duplicates;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Party;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.Tax;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.TaxAnswer;

/**
 * The {@code apply} action of the invoice inbox (ETP-6050): the eight operations, every refusal of
 * the error table, atomicity, the caps, the stable line index, the tax rebuild, the totals, the
 * status transitions and the {@code ADJUSTED} matrix. The DAL, the guards and the lookups are
 * mocked: what is asserted is the stored {@code CURRENT_DATA} and the row the action leaves.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxApply
 */
class InvoiceInboxApplyTest {

  @Test
  void changingKnownSupplierReevaluatesItsHistoryAndKeepsManualChoices() throws Exception {
    OcrLookups products = mock(OcrLookups.class);
    List<String> descriptions = List.of("Original supplier text");
    when(products.productHistory("V2", descriptions))
        .thenReturn(Optional.of(List.of(List.of(new HistoryProduct("P2", "Second vendor", 1)))));
    when(products.productCandidates(eq(descriptions), anyInt())).thenReturn(List.of(List.of()));
    JSONArray lines = new JSONArray("[{index:0,description:'Edited',product:{state:'linked',"
        + "id:'P1',matchedBy:'history'}},{index:1,product:{state:'linked',id:'MANUAL',"
        + "matchedBy:'manual'}}]");

    InvoiceInboxApplyRecompute.refreshSupplierProducts(products, "V2", lines,
        "{line_items:[{description:'Original supplier text'}]}");

    assertEquals("P2", lines.getJSONObject(0).getJSONObject("product").getString("id"));
    assertEquals("MANUAL", lines.getJSONObject(1).getJSONObject("product").getString("id"));
  }

  @Test
  void choosingAnUnlinkedSupplierClearsAStaleHistoryLinkWithoutOtherEvidence() throws Exception {
    OcrLookups products = mock(OcrLookups.class);
    List<String> descriptions = List.of("Original supplier text");
    when(products.productHistory(null, descriptions)).thenReturn(Optional.of(List.of(List.of())));
    when(products.productCandidates(eq(descriptions), anyInt())).thenReturn(List.of(List.of()));
    JSONArray lines = new JSONArray("[{index:0,product:{state:'linked',id:'P1',matchedBy:'history'}}]");

    InvoiceInboxApplyRecompute.refreshSupplierProducts(products, null, lines,
        "{line_items:[{description:'Original supplier text'}]}");

    JSONObject product = lines.getJSONObject(0).getJSONObject("product");
    assertEquals("ambiguous", product.getString("state"));
    assertTrue(product.isNull("id"));
  }

  /** What the row of the mocked inbox document holds, readable after the action ran. */
  private static final class RowState {
    String status = "PENDING_REVIEW";
    String errorCode;
    boolean reviewed;
    boolean adjusted;
    String currentData;
    String targetType = "PURCHASE_INVOICE";
  }

  private static final String DOC = "{version:1,header:{vendor:{state:'linked',matchedBy:'taxId',"
      + "id:'V1',name:'ACME',candidates:[{id:'V9',name:'Other'}],"
      + "extracted:{name:'ACME SL',taxId:'B1'},addressState:'PRESENT',locationId:'LOC1'},"
      + "documentNo:'FC-1',invoiceDate:'2026-11-02',totalAmount:169.4,totalSource:'lines',"
      + "paymentTerms:{id:'PT1',name:'Net 1',days:1},proposedPaymentTerms:null,"
      + "paymentMethod:{id:'PM1',name:'Efectivo'},paymentMethodSource:'printed',"
      + "paymentMethodRaw:'Efectivo',paymentMethodCandidates:[],paymentMethodSuggestions:[],"
      + "paymentMethodSimilarity:null,"
      + "dueDate:'2026-11-03',"
      + "duplicate:{state:'none',invoices:[],inbox:[]},receiver:{check:'absent'}},"
      + "lines:[" + line(0, "Tornillo", 10, 10) + "," + line(1, "Arandela", 2, 20) + "],"
      + "notices:[]}";

  private static String line(int index, String description, double quantity, double price) {
    return "{index:" + index + ",description:'" + description + "',quantity:" + quantity
        + ",unitPrice:" + price + ",taxRate:21,taxLabel:'',product:{state:'linked',id:'P1',"
        + "name:'Prod1',matchedBy:'name',candidates:[{id:'P2',name:'Prod2'}]},"
        + "tax:{state:'resolved',id:'T21',name:'21%',rate:21,candidates:[]}}";
  }

  private MockedStatic<OBDal> dalStatic;
  private static final String READABLE_ORG = "ORG-READABLE";
  private MockedStatic<OBContext> context;
  private MockedStatic<OBMessageUtils> messages;
  private MockedStatic<InvoiceInboxEditGate> gate;
  private MockedStatic<InvoiceInboxReview> review;
  private MockedStatic<InvoiceInboxDuplicates> duplicates;
  private MockedStatic<InvoiceInboxHeaderTermDefault> headerDefault;
  private OBDal dal;
  private OcrLookups lookups;
  private IncomingDocument row;
  private RowState state;
  private NeoResponse gateRefusal;
  private boolean lookupsAvailable;
  private JSONArray inboxFound;
  private String openedWith;

  @BeforeEach
  void setUp() throws Exception {
    state = new RowState();
    resetTermDatabase();
    state.currentData = DOC;
    inboxFound = new JSONArray();
    lookupsAvailable = true;
    gateRefusal = null;
    openedWith = null;
    dal = mock(OBDal.class);
    dalStatic = mockStatic(OBDal.class);
    dalStatic.when(OBDal::getInstance).thenReturn(dal);
    context = mockStatic(OBContext.class);
    OBContext obContext = mock(OBContext.class);
    when(obContext.getReadableOrganizations()).thenReturn(new String[] { READABLE_ORG });
    context.when(OBContext::getOBContext).thenReturn(obContext);
    messages = mockStatic(OBMessageUtils.class);
    row = mockRow();
    mockPaymentTerms(obContext);
    lookups = mockLookups();
    gate = mockStatic(InvoiceInboxEditGate.class, (Answer<Object>) inv -> {
      if (!"open".equals(inv.getMethod().getName())) {
        return inv.callRealMethod();
      }
      openedWith = inv.getArgument(1);
      InvoiceInboxEditGate.Opened opened = mock(InvoiceInboxEditGate.Opened.class);
      when(opened.refusal()).thenReturn(gateRefusal);
      when(opened.row()).thenReturn(gateRefusal == null ? row : null);
      return opened;
    });
    review = mockStatic(InvoiceInboxReview.class, (Answer<Object>) inv -> {
      switch (inv.getMethod().getName()) {
        case "lookupsFor":
          return lookupsAvailable ? Optional.of(lookups) : Optional.empty();
        case "respond":
          return NeoResponse.ok(new JSONObject().put("applied", true));
        default:
          return inv.callRealMethod();
      }
    });
    duplicates = mockStatic(InvoiceInboxDuplicates.class);
    duplicates.when(() -> InvoiceInboxDuplicates.find(any(), any(), any())).thenAnswer(inv -> inboxFound);
    headerDefault = mockStatic(InvoiceInboxHeaderTermDefault.class);
    headerDefault.when(() -> InvoiceInboxHeaderTermDefault.termId(any()))
        .thenAnswer(inv -> headerDefaultTermId);
  }

  @AfterEach
  void tearDown() {
    headerDefault.close();
    duplicates.close();
    review.close();
    gate.close();
    messages.close();
    context.close();
    dalStatic.close();
  }

  private void mockPaymentTerms(OBContext obContext) throws Exception {
    Client client = mock(Client.class);
    Organization organization = mock(Organization.class);
    User user = mock(User.class);
    when(client.getId()).thenReturn("CLIENT-1");
    when(organization.getId()).thenReturn(READABLE_ORG);
    when(user.getId()).thenReturn("USER-1");
    when(row.getClient()).thenReturn(client);
    when(row.getOrganization()).thenReturn(organization);
    when(obContext.getUser()).thenReturn(user);

    Connection connection = mock(Connection.class);
    Session session = mock(Session.class);
    when(dal.getSession()).thenReturn(session);
    when(session.doReturningWork(any())).thenAnswer(invocation -> {
      ReturningWork<?> work = invocation.getArgument(0);
      return work.execute(connection);
    });
    when(connection.prepareStatement(anyString()))
        .thenAnswer(invocation -> statementFor(invocation.getArgument(0)));
  }

  /** A payment term of the mocked database, with the facts the inbox reads from it. */
  private record TermRow(String id, String name, long days, boolean active, boolean installments,
      boolean nextBusinessDay) {
  }

  private static final TermRow NET_1 = new TermRow("PT1", "Net 1", 1, true, false, false);

  /** What the mocked payment-term queries answer; reset for every test. */
  private final Map<String, TermRow> termsById = new HashMap<>();
  private final Map<Long, TermRow> simpleTermsByDays = new HashMap<>();
  private TermRow defaultTerm;
  /** The id the purchase invoice header defaults give the payment term, null when they give none. */
  private String headerDefaultTermId;
  private String vendorTermId;
  /** The selectable payment methods (id, name) of the mocked database, reset for every test. */
  private List<String[]> methodPool;
  /** The methods of the vendor's last confirmed invoices (newest first) and its card method. */
  private List<String> methodHistory;
  private String vendorMethodId;
  private boolean fixedPayDays;
  /** The day of the month the supplier pays on (native overrides the term's days), or null. */
  private Integer payDay;
  /** A simple term of those days in an organization outside the document's tree: name, org name. */
  private String[] termOutsideTheTree;

  private void resetTermDatabase() {
    termsById.clear();
    simpleTermsByDays.clear();
    defaultTerm = NET_1;
    headerDefaultTermId = null;
    vendorTermId = "PT1";
    methodPool = List.of(new String[] { "PM1", "Efectivo" }, new String[] { "PM2", "Tarjeta" },
        new String[] { "PM3", "Transferencia BBVA" });
    methodHistory = List.of();
    vendorMethodId = null;
    fixedPayDays = false;
    payDay = null;
    termOutsideTheTree = null;
  }

  /** The statement the payment-term helper prepares: what it answers depends on its SQL. */
  private PreparedStatement statementFor(String sql) throws Exception {
    PreparedStatement query = mock(PreparedStatement.class);
    Map<Integer, Object> bound = new HashMap<>();
    org.mockito.Mockito.doAnswer(binding -> bound.put(binding.getArgument(0), binding.getArgument(1)))
        .when(query).setString(anyInt(), any());
    org.mockito.Mockito.doAnswer(binding -> bound.put(binding.getArgument(0), binding.getArgument(1)))
        .when(query).setDate(anyInt(), any(Date.class));
    org.mockito.Mockito.doAnswer(binding -> bound.put(binding.getArgument(0), binding.getArgument(1)))
        .when(query).setLong(anyInt(), org.mockito.ArgumentMatchers.anyLong());
    when(query.executeQuery()).thenAnswer(i -> answer(sql, bound));
    return query;
  }

  private ResultSet answer(String sql, Map<Integer, Object> bound) throws Exception {
    ResultSet result = mock(ResultSet.class);
    if (sql.contains("fin_paymentmethod m")) {
      rowsOf(result, methodPool, 2);
    } else if (sql.contains("from c_invoice i")) {
      rowsOf(result, methodHistory.stream().map(id -> new String[] { id }).toList(), 1);
    } else if (sql.contains("po_paymentmethod_id from c_bpartner")) {
      rowsOf(result, vendorMethodId == null ? List.<String[]>of()
          : List.<String[]>of(new String[] { vendorMethodId }), 1);
    } else if (sql.contains("po_fixmonthday is not null")) {
      when(result.next()).thenReturn(true);
      when(result.getBoolean(1)).thenReturn(fixedPayDays);
    } else if (sql.contains("join ad_org o")) {
      when(result.next()).thenReturn(termOutsideTheTree != null);
      if (termOutsideTheTree != null) {
        when(result.getString(1)).thenReturn(termOutsideTheTree[0]);
        when(result.getString(2)).thenReturn(termOutsideTheTree[1]);
      }
    } else if (sql.contains("po_paymentterm_id from c_bpartner")) {
      when(result.next()).thenReturn(vendorTermId != null);
      when(result.getString(1)).thenReturn(vendorTermId);
    } else if (sql.contains("c_get_isoweek_day")) {
      Date day = (Date) bound.get(1);
      when(result.next()).thenReturn(true);
      when(result.getBoolean(1)).thenReturn(day.toLocalDate().getDayOfWeek().getValue() >= 6);
    } else if (sql.contains("cast(null as numeric)")) {
      Date invoiceDate = (Date) bound.get(4);
      when(result.next()).thenReturn(true);
      when(result.getDate(1)).thenReturn(dueOf(invoiceDate, (Long) bound.get(2),
          "Y".equals(bound.get(3))));
    } else {
      TermRow found = termRow(sql, bound);
      when(result.next()).thenReturn(found != null);
      if (found != null) {
        Date invoiceDate = (Date) bound.get(2);
        when(result.getString(1)).thenReturn(found.id());
        when(result.getString(2)).thenReturn(found.name());
        when(result.getLong(3)).thenReturn(found.days());
        when(result.getDate(4)).thenReturn(dueOf(invoiceDate, found.days(),
            found.nextBusinessDay()));
        when(result.getBoolean(5)).thenReturn(found.active());
        when(result.getBoolean(6)).thenReturn(found.installments());
        when(result.getBoolean(7)).thenReturn(found.nextBusinessDay());
      }
    }
    return result;
  }

  /** Answers the rows in order: {@code next()} advances, {@code getString(n)} reads the current. */
  private static void rowsOf(ResultSet result, List<String[]> rows, int columns) throws Exception {
    int[] cursor = { 0 };
    when(result.next()).thenAnswer(i -> cursor[0]++ < rows.size());
    for (int column = 1; column <= columns; column++) {
      int index = column - 1;
      when(result.getString(column)).thenAnswer(i -> rows.get(cursor[0] - 1)[index]);
    }
  }

  private TermRow termRow(String sql, Map<Integer, Object> bound) {
    if (sql.contains("pt.netdays = ?")) {
      return simpleTermsByDays.get(bound.get(5));
    }
    if (sql.contains("pt.isdefault = 'Y'")) {
      return defaultTerm;
    }
    Object id = bound.get(5);
    TermRow byId = termsById.get(id);
    if (byId == null) {
      byId = simpleTermsByDays.values().stream().filter(t -> t.id().equals(id)).findFirst()
          .orElse(NET_1);
    }
    return byId;
  }

  /**
   * The native due date: the days from the invoice date, moved to Monday when it is a weekend and,
   * for a supplier with a pay day, to the first such day of the month on or after it.
   */
  private Date dueOf(Date invoiceDate, long days, boolean nextBusinessDay) {
    if (invoiceDate == null) {
      return null;
    }
    java.time.LocalDate due = invoiceDate.toLocalDate().plusDays(days);
    while (nextBusinessDay && due.getDayOfWeek().getValue() > 5) {
      due = due.plusDays(1);
    }
    while (payDay != null && due.getDayOfMonth() != payDay) {
      due = due.plusDays(1);
    }
    return Date.valueOf(due);
  }

  /** The supplier pays only on this day of the month. */
  private void supplierPaysOnDay(int day) {
    fixedPayDays = true;
    payDay = day;
  }

  private IncomingDocument mockRow() {
    IncomingDocument mocked = mock(IncomingDocument.class);
    when(mocked.getStatus()).thenAnswer(i -> state.status);
    when(mocked.getErrorCode()).thenAnswer(i -> state.errorCode);
    when(mocked.getCurrentData()).thenAnswer(i -> state.currentData);
    when(mocked.getTargetType()).thenAnswer(i -> state.targetType);
    when(mocked.isReviewed()).thenAnswer(i -> state.reviewed);
    when(mocked.isAdjusted()).thenAnswer(i -> state.adjusted);
    when(mocked.getId()).thenReturn("R1");
    org.mockito.Mockito.doAnswer(i -> {
      state.status = i.getArgument(0);
      return null;
    }).when(mocked).setStatus(anyString());
    org.mockito.Mockito.doAnswer(i -> {
      state.errorCode = i.getArgument(0);
      return null;
    }).when(mocked).setErrorCode(any());
    org.mockito.Mockito.doAnswer(i -> {
      state.reviewed = i.getArgument(0);
      return null;
    }).when(mocked).setReviewed(any());
    org.mockito.Mockito.doAnswer(i -> {
      state.adjusted = i.getArgument(0);
      return null;
    }).when(mocked).setAdjusted(any());
    org.mockito.Mockito.doAnswer(i -> {
      state.currentData = i.getArgument(0);
      return null;
    }).when(mocked).setCurrentData(any());
    return mocked;
  }

  private static OcrLookups mockLookups() {
    OcrLookups mocked = mock(OcrLookups.class);
    when(mocked.vendorById("V2")).thenReturn(Optional.of(new Party("V2", "Beta")));
    when(mocked.vendorById("V3")).thenReturn(Optional.of(new Party("V3", "Gamma")));
    when(mocked.vendorAddress("V2")).thenReturn(new Address(AddressState.PRESENT, "LOC2"));
    when(mocked.vendorAddress("V3")).thenReturn(new Address(AddressState.MISSING, null));
    when(mocked.productById("P2")).thenReturn(Optional.of(new Party("P2", "Prod2")));
    when(mocked.taxById(eq("T10"), any())).thenReturn(
        Optional.of(new Tax("T10", "10%", new BigDecimal("10.00"))));
    when(mocked.productCategoryById("C1")).thenReturn(Optional.of(new Party("C1", "Cat")));
    when(mocked.uomById("U1")).thenReturn(Optional.of(new Party("U1", "Unit")));
    when(mocked.duplicates(anyString(), anyString())).thenReturn(new Duplicates(true, List.of()));
    when(mocked.defaultTax(any(), any(), any())).thenAnswer(inv -> {
      BigDecimal rate = inv.getArgument(2);
      Tax tax = rate == null ? new Tax("TDEF", "Default 4%", new BigDecimal("4"))
          : new Tax("T" + rate.stripTrailingZeros().toPlainString(),
              rate.stripTrailingZeros().toPlainString() + "%", rate);
      return new TaxAnswer(true, tax, List.of(tax));
    });
    return mocked;
  }

  // ------------------------------------------------------------------ helpers

  /** The document a test is arranging: serialized when the action runs, so it can be edited after. */
  private JSONObject pending;

  private JSONObject use(JSONObject document) {
    pending = document;
    return document;
  }

  /** Stores the arranged document in the row and returns what the row holds. */
  private String commit() {
    if (pending != null) {
      state.currentData = pending.toString();
      pending = null;
    }
    return state.currentData;
  }

  private static JSONObject doc() throws Exception {
    return new JSONObject(DOC);
  }

  private static JSONObject op(String json) throws Exception {
    return new JSONObject(json);
  }

  private NeoResponse apply(String... operations) throws Exception {
    commit();
    JSONArray array = new JSONArray();
    for (String operation : operations) {
      array.put(op(operation));
    }
    return InvoiceInboxApply.apply("R1", new JSONObject().put("updated", "T").put("operations",
        array));
  }

  private JSONObject saved() throws Exception {
    return new JSONObject(state.currentData);
  }

  private JSONObject header() throws Exception {
    return saved().getJSONObject("header");
  }

  private JSONObject lineAt(int position) throws Exception {
    return saved().getJSONArray("lines").getJSONObject(position);
  }

  private static void assertRefusal(NeoResponse response, int status, String code)
      throws Exception {
    assertEquals(status, response.getHttpStatus());
    assertEquals(code, response.getBody().getJSONObject("error").getString("code"));
  }

  private static void assertSaved(NeoResponse response) throws Exception {
    assertEquals(200, response.getHttpStatus());
    assertTrue(response.getBody().optBoolean("applied"));
  }

  private void assertNothingWritten(String before) {
    verify(dal, never()).save(any());
    verify(dal, never()).flush();
    assertEquals(before, state.currentData);
    assertFalse(state.adjusted);
  }

  private void assertWritten() {
    verify(dal).save(row);
    verify(dal).flush();
  }

  // ------------------------------------------------------------------ the request shape

  @Test
  void aNullBodyIsInvalid() throws Exception {
    assertRefusal(InvoiceInboxApply.apply("R1", null), 400, "invalid_request");
  }

  @Test
  void anUnknownTopLevelKeyIsInvalid() throws Exception {
    JSONObject body = new JSONObject().put("updated", "T").put("operations",
        new JSONArray().put(op("{op:'addLine'}"))).put("extra", 1);

    assertRefusal(InvoiceInboxApply.apply("R1", body), 400, "invalid_request");
    verify(dal, never()).save(any());
  }

  @Test
  void aMissingOrBlankTokenIsMissingUpdated() throws Exception {
    JSONArray ops = new JSONArray().put(op("{op:'addLine'}"));

    assertRefusal(InvoiceInboxApply.apply("R1", new JSONObject().put("operations", ops)), 400,
        "missing_updated");
    assertRefusal(InvoiceInboxApply.apply("R1",
        new JSONObject().put("updated", "  ").put("operations", ops)), 400, "missing_updated");
    assertRefusal(InvoiceInboxApply.apply("R1",
        new JSONObject().put("updated", JSONObject.NULL).put("operations", ops)), 400,
        "missing_updated");
  }

  @Test
  void aTokenThatIsNotAStringIsInvalid() throws Exception {
    JSONArray ops = new JSONArray().put(op("{op:'addLine'}"));

    assertRefusal(InvoiceInboxApply.apply("R1",
        new JSONObject().put("updated", 123).put("operations", ops)), 400, "invalid_request");
  }

  @Test
  void zeroOrMoreThanFiftyOperationsAreInvalid() throws Exception {
    assertRefusal(InvoiceInboxApply.apply("R1",
        new JSONObject().put("updated", "T").put("operations", new JSONArray())), 400,
        "invalid_request");
    assertRefusal(InvoiceInboxApply.apply("R1", new JSONObject().put("updated", "T")), 400,
        "invalid_request");
    JSONArray many = new JSONArray();
    for (int i = 0; i < 51; i++) {
      many.put(op("{op:'setHeader',documentNo:'FC-1'}"));
    }
    assertRefusal(InvoiceInboxApply.apply("R1",
        new JSONObject().put("updated", "T").put("operations", many)), 400, "invalid_request");
    verify(dal, never()).save(any());
  }

  @Test
  void exactlyFiftyOperationsAreAccepted() throws Exception {
    String[] ops = new String[50];
    java.util.Arrays.fill(ops, "{op:'setHeader',documentNo:'FC-1'}");

    assertSaved(apply(ops));
  }

  @Test
  void anUnknownOperationKeyOrShapeIsInvalid() throws Exception {
    String before = commit();
    String[] bad = {
        "{op:'explode'}",
        "{op:'setHeader',totalAmount:1}",
        "{op:'setHeader',vendor:'x'}",
        "{op:'setHeader',currency:'EUR'}",
        "{op:'setLine',quantity:1}",
        "{op:'setLine',index:-1,quantity:1}",
        "{op:'setLine',index:1.5,quantity:1}",
        "{op:'setLine',index:'0',quantity:1}",
        "{op:'setLine',index:0,color:'red'}",
        "{op:'addLine',index:3}",
        "{op:'removeLine'}",
        "{op:'selectVendor',id:'  '}",
        "{op:'selectVendor'}",
        "{op:'selectVendor',id:12}",
        "{op:'selectProduct',index:0}",
        "{op:'newVendor',fields:'x'}",
        "{op:'newVendor',fields:{color:'red'}}",
        "{op:'newProduct',index:0,categoryId:5}",
        "{op:'newProduct',index:0,color:'red'}" };
    for (String operation : bad) {
      assertRefusal(apply(operation), 400, "invalid_request");
    }
    assertNothingWritten(before);
  }

  @Test
  void aNonObjectOperationIsInvalid() throws Exception {
    JSONArray ops = new JSONArray().put("addLine");

    assertRefusal(InvoiceInboxApply.apply("R1",
        new JSONObject().put("updated", "T").put("operations", ops)), 400, "invalid_request");
  }

  @Test
  void aBodyOverSixtyFourKilobytesIsRefusedAsTooLarge() throws Exception {
    String big = "x".repeat(70_000);
    JSONObject operation = op("{op:'setHeader'}").put("documentNo", big);
    JSONObject body = new JSONObject().put("updated", "T").put("operations",
        new JSONArray().put(operation));

    assertRefusal(InvoiceInboxApply.apply("R1", body), 413, "request_too_large");
    verify(dal, never()).save(any());
  }

  // ------------------------------------------------------------------ the guards

  @Test
  void theGuardsRefusalIsAnsweredAsIsAndNothingIsWritten() throws Exception {
    String before = commit();
    gateRefusal = InvoiceInboxEditGate.refuse(409, "stale_document",
        InvoiceInboxMessages.STALE_DOCUMENT, null);

    NeoResponse response = apply("{op:'setHeader',documentNo:'FC-2'}");

    assertRefusal(response, 409, "stale_document");
    assertNothingWritten(before);
  }

  @Test
  void theTokenIsPassedTrimmedToTheGuards() throws Exception {
    JSONObject body = new JSONObject().put("updated", "  2026-11-13T10:00:00.123+01:00 ")
        .put("operations", new JSONArray().put(op("{op:'setHeader',documentNo:'FC-1'}")));

    InvoiceInboxApply.apply("R1", body);

    assertEquals("2026-11-13T10:00:00.123+01:00", openedWith);
  }

  @Test
  void aNotEditableRefusalCarriesTheDocumentStatus() throws Exception {
    gateRefusal = InvoiceInboxEditGate.refuse(409, "not_editable", InvoiceInboxMessages.NOT_EDITABLE,
        InvoiceInboxEditGate.details("documentStatus", "CONFIRMED"), "status", "CONFIRMED");

    NeoResponse response = apply("{op:'addLine'}");

    assertRefusal(response, 409, "not_editable");
    assertEquals("CONFIRMED",
        response.getBody().getJSONObject("error").getString("documentStatus"));
  }

  // ------------------------------------------------------------------ setHeader

  @Test
  void setHeaderChangesTheDocumentNumberAndSyncsTheSummary() throws Exception {
    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals("FC-2", header().getString("documentNo"));
    assertWritten();
    verify(row).setOrderReference("FC-2");
    assertEquals("PENDING_REVIEW", state.status);
    assertNull(state.errorCode);
    assertTrue(state.adjusted);
  }

  @Test
  void setHeaderWithTheSameValueWritesNothingAndDoesNotMark() throws Exception {
    String before = commit();

    assertSaved(apply("{op:'setHeader',documentNo:'FC-1',invoiceDate:'2026-11-02'}"));

    assertNothingWritten(before);
  }

  @Test
  void aNullDocumentNumberEqualsAnEmptyOne() throws Exception {
    use(doc()).getJSONObject("header").put("documentNo", "");
    String before = commit();

    apply("{op:'setHeader',documentNo:null}");

    assertNothingWritten(before);
  }

  @Test
  void theDocumentNumberIsCleanedAsAnExtractedText() throws Exception {
    apply("{op:'setHeader',documentNo:'  FC\\n  9\\u0000\\u200b '}");

    assertEquals("FC 9", header().getString("documentNo"));
  }

  @Test
  void aDocumentNumberOverTwoHundredCharactersIsCutAtTwoHundred() throws Exception {
    apply("{op:'setHeader',documentNo:'" + "9".repeat(500) + "'}");

    assertEquals(200, header().getString("documentNo").length());
  }

  @Test
  void aDocumentNumberOverTwentyIsAValidationNotARefusal() throws Exception {
    NeoResponse response = apply("{op:'setHeader',documentNo:'" + "A".repeat(21) + "'}");

    assertSaved(response);
    assertEquals("ERROR", state.status);
    assertEquals("REFERENCE_TOO_LONG", state.errorCode);
    verify(row).setOrderReference(null);
  }

  @Test
  void aDocumentNumberThatIsNotAStringIsInvalidValue() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',documentNo:5}");

    assertRefusal(response, 422, "invalid_value");
    assertEquals("documentNo", response.getBody().getJSONObject("error").getString("field"));
    assertNothingWritten(before);
  }

  @Test
  void setHeaderChangesTheDateAndRebuildsEveryTaxWithIt() throws Exception {
    apply("{op:'setHeader',invoiceDate:'2026-11-05'}");

    assertEquals("2026-11-05", header().getString("invoiceDate"));
    verify(lookups).defaultTax(eq("LOC1"), eq("2026-11-05"),
        org.mockito.ArgumentMatchers.argThat(r -> r.compareTo(new BigDecimal("21")) == 0));
    assertEquals("resolved", lineAt(0).getJSONObject("tax").getString("state"));
    assertTrue(state.adjusted);
  }

  // ------------------------------------------------------------------ the global discount (ETP-6361)

  @Test
  void setHeaderStoresAGlobalDiscountAndMarksTheDocumentAdjusted() throws Exception {
    assertSaved(apply("{op:'setHeader',discount:10}"));

    assertEquals(10.0, header().getDouble("discount"), 0.0);
    assertTrue(state.adjusted);
    assertWritten();
  }

  @Test
  void theTotalFollowsTheGlobalDiscount() throws Exception {
    // two lines: 10 x 10 and 2 x 20 = 140 net at 21 %; 10 % off: 126 + 26.46
    apply("{op:'setHeader',discount:10}");

    assertEquals(152.46, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void aZeroOrNullDiscountRemovesTheKey() throws Exception {
    apply("{op:'setHeader',discount:10}");
    apply("{op:'setHeader',discount:0}");
    assertFalse(header().has("discount"));

    apply("{op:'setHeader',discount:10}");
    apply("{op:'setHeader',discount:null}");
    assertFalse(header().has("discount"));
  }

  @Test
  void theLimitsOfTheDiscountAreZeroAndOneHundredInclusive() throws Exception {
    assertSaved(apply("{op:'setHeader',discount:100}"));
    assertEquals(100.0, header().getDouble("discount"), 0.0);
    assertSaved(apply("{op:'setHeader',discount:0.0001}"));
  }

  @Test
  void aDiscountOutOfRangeOrNotANumberIsRefusedAndNothingIsWritten() throws Exception {
    String before = commit();
    for (String value : new String[] { "-1", "-0.0001", "100.0001", "150", "'ten'", "true" }) {
      NeoResponse response = apply("{op:'setHeader',discount:" + value + "}");

      assertRefusal(response, 422, "invalid_discount");
      JSONObject error = response.getBody().getJSONObject("error");
      assertEquals("discount", error.getString("field"));
      assertEquals(0, error.getInt("min"));
      assertEquals(100, error.getInt("max"));
    }
    assertNothingWritten(before);
  }

  @Test
  void anInvalidDiscountNextToAValidEditPersistsNeither() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',documentNo:'FC-9',discount:101}");

    assertRefusal(response, 422, "invalid_discount");
    assertNothingWritten(before);
  }

  @Test
  void theSameDiscountAgainWritesNothingAndDoesNotMark() throws Exception {
    use(doc()).getJSONObject("header").put("discount", 10);
    String before = commit();

    assertSaved(apply("{op:'setHeader',discount:10}"));

    assertNothingWritten(before);
  }

  @Test
  void anInvalidDateIsInvalidValue() throws Exception {
    String before = commit();
    for (String date : new String[] { "'02/11/2026'", "'1899-12-31'", "'2101-01-01'",
        "'2026-02-30'", "'2026-1-2'", "20261102", "true" }) {
      NeoResponse response = apply("{op:'setHeader',invoiceDate:" + date + "}");
      assertRefusal(response, 422, "invalid_value");
      assertEquals("invoiceDate",
          response.getBody().getJSONObject("error").getString("field"));
    }
    assertNothingWritten(before);
  }

  @Test
  void aDueDateBeforeTheInvoiceDateRefusesTheEdit() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',dueDate:'2026-11-01'}");

    assertRefusal(response, 422, "invalid_value");
    assertEquals("dueDate", response.getBody().getJSONObject("error").getString("field"));
    assertNothingWritten(before);
  }

  @Test
  void clearingTheDateMakesTheDocumentInvalid() throws Exception {
    assertSaved(apply("{op:'setHeader',invoiceDate:null}"));

    assertTrue(header().isNull("invoiceDate"));
    assertEquals("ERROR", state.status);
    assertEquals("MISSING_FIELDS", state.errorCode);
    assertTrue(saved().getJSONObject("validation").getJSONArray("missing").toString()
        .contains("invoiceDate"));
    verify(row).setInvoiceDate(null);
  }

  @Test
  void clearingAnAlreadyEmptyDateIsANoOpForNullAndBlank() throws Exception {
    use(doc()).getJSONObject("header").put("invoiceDate", JSONObject.NULL);
    String before = commit();

    apply("{op:'setHeader',invoiceDate:null}");
    apply("{op:'setHeader',invoiceDate:''}");

    assertNothingWritten(before);
  }

  // ------------------------------------------------------------------ setLine

  @Test
  void setLineQuantityRecomputesTheTotalFromTheLines() throws Exception {
    assertSaved(apply("{op:'setLine',index:0,quantity:12}"));

    assertEquals(12, lineAt(0).getDouble("quantity"), 0);
    // 12 x 10 + 2 x 20 = 160, tax 21 % = 33.60
    assertEquals(193.6, header().getDouble("totalAmount"), 0.0001);
    verify(row).setGrandTotalAmount(new BigDecimal("193.60"));
    assertTrue(state.adjusted);
  }

  @Test
  void aNumberEqualAtTheStoredScaleIsNoChange() throws Exception {
    String before = commit();

    apply("{op:'setLine',index:0,quantity:10.00004,unitPrice:10.0,taxRate:21.001}");

    assertNothingWritten(before);
  }

  @Test
  void theNumbersAreRoundedHalfUpToTheStoredScale() throws Exception {
    apply("{op:'setLine',index:0,quantity:1.23455,unitPrice:0.3555555,taxRate:7.005}");

    assertEquals(1.2346, lineAt(0).getDouble("quantity"), 0);
    assertEquals(0.355556, lineAt(0).getDouble("unitPrice"), 0, "the price keeps 6 decimals");
    assertEquals(7.01, lineAt(0).getDouble("taxRate"), 0);
  }

  @Test
  void aLineBasedTaxIsRoundedPerLineAndStampedOnTheTaxBlock() throws Exception {
    when(lookups.taxDocAmountModes(any())).thenReturn(java.util.Map.of("T21", "L"));
    use(doc()).getJSONArray("lines").getJSONObject(0).put("quantity", 1).put("unitPrice", 0.25)
        .put("taxRate", 10);
    use(pending);
    JSONObject second = pending.getJSONArray("lines").getJSONObject(1);
    second.put("quantity", 1).put("unitPrice", 0.25).put("taxRate", 10);

    apply("{op:'setLine',index:0,description:'x'}");

    assertEquals("L", lineAt(0).getJSONObject("tax").getString("docTaxAmount"));
    // two lines of 0.25 at 10 %, per line round2(0.025) = 0.03 twice: 0.50 + 0.06
    assertEquals(0.56, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void aPriceOfSixDecimalsIsKeptAsIs() throws Exception {
    apply("{op:'setLine',index:0,unitPrice:0.123457}");

    assertEquals(0.123457, lineAt(0).getDouble("unitPrice"), 0);
  }

  @Test
  void theMissingCurrencyIsDerivedOnceAndAVendorChangeDoesNotMoveIt() throws Exception {
    rowOwnedByRowOrgAndClient();
    when(lookups.documentCurrency(any(), any())).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("JPY", "JPY", "Y", 0)));
    when(lookups.currencyById("JPY")).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("JPY", "JPY", "Y", 0)));

    apply("{op:'setLine',index:0,quantity:3}");
    assertEquals("JPY", header().getString("currencyId"));
    // 3 x 10 + 2 x 20 = 70 at 21 % -> scale 0: tax round0(14.7) = 15, total 85
    assertEquals(85, header().getDouble("totalAmount"), 0);
    verify(lookups, times(1)).documentCurrency(isNull(), eq("ROW-ORG"));

    apply("{op:'selectVendor',id:'V2'}");
    assertEquals("JPY", header().getString("currencyId"), "the vendor infers no currency");
    assertEquals(85, header().getDouble("totalAmount"), 0);
    verify(lookups, times(1)).documentCurrency(any(), any());
    verify(lookups, never()).documentCurrency(eq("V2"), any());
  }

  /**
   * Stores a JPY document whose header carries the given source/unavailable marks, then switches
   * vendor. The lookups would answer USD for any vendor: the stored currency must win.
   */
  private void switchVendorWith(String source, String unavailable) throws Exception {
    when(lookups.documentCurrency(any(), any())).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("USD", "USD", "$", 2)));
    when(lookups.currencyById("JPY")).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("JPY", "JPY", "Y", 0)));
    JSONObject head = use(doc()).getJSONObject("header").put("currencyId", "JPY");
    if (source != null) {
      head.put("currencySource", source);
    }
    if (unavailable != null) {
      head.put("currencyUnavailable", unavailable);
    }
    apply("{op:'selectVendor',id:'V2'}");
  }

  @Test
  void aPrintedCurrencySurvivesAVendorChange() throws Exception {
    switchVendorWith("printed", null);

    assertEquals("JPY", header().getString("currencyId"));
    assertEquals("printed", header().getString("currencySource"));
  }

  @Test
  void aChosenCurrencySurvivesAVendorChange() throws Exception {
    switchVendorWith("manual", null);

    assertEquals("JPY", header().getString("currencyId"));
    assertEquals("manual", header().getString("currencySource"));
  }

  @Test
  void aDefaultedCurrencyIsKeptOnAVendorChange() throws Exception {
    switchVendorWith("default", null);

    assertEquals("JPY", header().getString("currencyId"));
    assertEquals("default", header().getString("currencySource"));
    verify(lookups, never()).documentCurrency(any(), any());
  }

  @Test
  void aCurrencyWithNoSourceIsKeptOnAVendorChange() throws Exception {
    switchVendorWith(null, null);

    assertEquals("JPY", header().getString("currencyId"));
    assertFalse(header().has("currencySource"));
    verify(lookups, never()).documentCurrency(any(), any());
  }

  @Test
  void anUnavailablePrintedCurrencyIsKeptOnAVendorChange() throws Exception {
    switchVendorWith("default", "XYZ");

    assertEquals("XYZ", header().getString("currencyUnavailable"));
  }

  @Test
  void aStoredCurrencyGivesTheScaleWithoutDerivingItAgain() throws Exception {
    when(lookups.currencyById("JPY")).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("JPY", "JPY", "Y", 0)));
    use(doc()).getJSONObject("header").put("currencyId", "JPY");

    apply("{op:'setLine',index:0,quantity:3}");

    assertEquals("JPY", header().getString("currencyId"));
    // 3 x 10 + 2 x 20 = 70 at 21 % -> scale 0: tax round0(14.7) = 15, total 85
    assertEquals(85, header().getDouble("totalAmount"), 0);
    verify(lookups, never()).documentCurrency(any(), any());
  }

  @Test
  void aStoredCurrencyThatCannotBeReadIsKeptAndTheTotalIsInCents() throws Exception {
    use(doc()).getJSONObject("header").put("currencyId", "GONE");

    apply("{op:'setLine',index:0,quantity:3}");

    assertEquals("GONE", header().getString("currencyId"));
    assertEquals(84.7, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void aVendorChangeKeepsTheStoredCurrencyEvenWhenItsScaleCannotBeRead() throws Exception {
    use(doc()).getJSONObject("header").put("currencyId", "JPY");

    apply("{op:'selectVendor',id:'V2'}");

    assertEquals("JPY", header().getString("currencyId"));
    assertEquals(169.4, header().getDouble("totalAmount"), 0.0001, "unknown scale: cents");
    verify(lookups, never()).documentCurrency(any(), any());
  }

  @Test
  void aVendorChangeOnADocumentWithNoCurrencyStoresTheDefaultWhateverTheVendor()
      throws Exception {
    rowOwnedByRowOrgAndClient();
    when(lookups.documentCurrency(any(), any())).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("EUR", "EUR", "E", 2)));

    apply("{op:'selectVendor',id:'V2'}");
    assertEquals("EUR", header().getString("currencyId"));

    state = new RowState();
    apply("{op:'newVendor'}");
    assertEquals("EUR", header().getString("currencyId"), "a non-linked vendor gets it too");
    verify(lookups, times(2)).documentCurrency(isNull(), eq("ROW-ORG"));
    verify(lookups, never()).documentCurrency(notNull(), any());
  }

  @Test
  void aPrintedTotalIsNeverTouchedByTheCurrencyNorTheEditsToTheLines() throws Exception {
    when(lookups.documentCurrency(any(), any())).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("JPY", "JPY", "Y", 0)));
    use(doc()).getJSONObject("header").put("totalSource", "printed").put("totalAmount", 169.4);

    apply("{op:'setLine',index:0,quantity:3}", "{op:'selectVendor',id:'V2'}");

    assertEquals(169.4, header().getDouble("totalAmount"), 0);
    assertEquals("printed", header().getString("totalSource"));
  }

  @Test
  void aCurrencyOfThreeDecimalsKeepsThreeInTheTotal() throws Exception {
    when(lookups.documentCurrency(any(), any())).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("KWD", "KWD", "K", 3)));
    use(doc()).getJSONArray("lines").getJSONObject(0).put("quantity", 1).put("unitPrice", 0.12345);
    pending.getJSONArray("lines").getJSONObject(1).put("quantity", 1).put("unitPrice", 0);

    apply("{op:'setLine',index:1,description:'x'}");

    // net 0.123 (0.12345 to 3 decimals), tax 21 % = 0.02583 -> 0.026
    assertEquals(0.149, header().getDouble("totalAmount"), 0.00001);
  }

  @Test
  void theInputScalesAreFourSixFourAndTwoAndNothingBeyondIsStored() throws Exception {
    apply("{op:'setLine',index:0,quantity:1.00005,unitPrice:0.0000005,discount:12.34565,"
        + "taxRate:4.995}");

    assertEquals(1.0001, lineAt(0).getDouble("quantity"), 0);
    assertEquals(0.000001, lineAt(0).getDouble("unitPrice"), 0);
    assertEquals(12.3457, lineAt(0).getDouble("discount"), 0);
    assertEquals(5.0, lineAt(0).getDouble("taxRate"), 0);
    assertEquals(4, InvoiceInboxApply.QUANTITY_SCALE);
    assertEquals(6, InvoiceInboxApply.PRICE_SCALE);
    assertEquals(4, InvoiceInboxApply.DISCOUNT_SCALE);
  }

  @Test
  void aValueThatRoundsToTheStoredOneAtItsScaleIsNoChangeAndNeverMarks() throws Exception {
    apply("{op:'setLine',index:0,unitPrice:0.1234567}");
    assertEquals(0.123457, lineAt(0).getDouble("unitPrice"), 0);
    assertTrue(state.adjusted);
    state.adjusted = false;

    assertSaved(apply("{op:'setLine',index:0,unitPrice:0.1234571}"));

    assertFalse(state.adjusted, "0.1234571 is 0.123457 at six decimals: nothing changed");
    verify(dal, times(1)).save(any());
  }

  @Test
  void aSevenDecimalPriceThatDiffersAtTheSixthDecimalDoesMark() throws Exception {
    apply("{op:'setLine',index:0,unitPrice:0.123457}");
    state.adjusted = false;

    apply("{op:'setLine',index:0,unitPrice:0.1234575}");

    assertEquals(0.123458, lineAt(0).getDouble("unitPrice"), 0);
    assertTrue(state.adjusted);
  }

  @Test
  void aNegativeQuantityIsAcceptedAndTheTotalIsACredit() throws Exception {
    assertSaved(apply("{op:'setLine',index:0,quantity:-3}"));

    assertEquals(-3, lineAt(0).getDouble("quantity"), 0);
    // -3 x 10 + 2 x 20 = 10 at 21 %
    assertEquals(12.1, header().getDouble("totalAmount"), 0.0001);
    assertEquals("PENDING_REVIEW", state.status, "a credit line is a valid document");
  }

  @Test
  void aNegativePriceIsAcceptedAndTheTotalCanGoBelowZeroWithoutBecomingAnError()
      throws Exception {
    assertSaved(apply("{op:'setLine',index:0,unitPrice:-10}"));

    assertEquals(-10, lineAt(0).getDouble("unitPrice"), 0);
    // 10 x -10 + 2 x 20 = -60 at 21 % = -72.60
    assertEquals(-72.6, header().getDouble("totalAmount"), 0.0001);
    assertEquals("PENDING_REVIEW", state.status);
    assertTrue(saved().getJSONObject("validation").getBoolean("valid"));
  }

  @Test
  void aZeroQuantityIsAcceptedAndTheDocumentStaysValid() throws Exception {
    assertSaved(apply("{op:'setLine',index:0,quantity:0,unitPrice:0}"));

    assertEquals(0, lineAt(0).getDouble("quantity"), 0);
    assertEquals(0, lineAt(0).getDouble("unitPrice"), 0);
    assertEquals(48.4, header().getDouble("totalAmount"), 0.0001);
    assertEquals("PENDING_REVIEW", state.status);
  }

  @Test
  void aCreditDocumentWithLineBasedTaxRoundsEachNegativeLineAway() throws Exception {
    when(lookups.taxDocAmountModes(any())).thenReturn(java.util.Map.of("T21", "L"));
    use(doc()).getJSONArray("lines").getJSONObject(0).put("quantity", -1).put("unitPrice", 0.125);
    pending.getJSONArray("lines").getJSONObject(1).put("quantity", -1).put("unitPrice", 0.125);

    apply("{op:'setLine',index:0,description:'x'}");

    // each net -0.13, tax per line -0.0273 -> -0.03: -0.26 + -0.06
    assertEquals(-0.32, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void aNullQuantityOrPriceMakesTheDocumentAnErrorWithTheLineAndFieldInTheVerdict()
      throws Exception {
    assertSaved(apply("{op:'setLine',index:1,quantity:null}"));

    assertEquals("ERROR", state.status);
    assertTrue(saved().getJSONObject("validation").getJSONArray("missing").toString()
        .contains("line[1].quantity"));
  }

  @Test
  void aDiscountOutsideZeroToHundredIsRefusedAndNothingIsWritten() throws Exception {
    String before = commit();

    assertRefusal(apply("{op:'setLine',index:0,discount:100.01}"), 422, "invalid_value");
    assertRefusal(apply("{op:'setLine',index:0,discount:-1}"), 422, "invalid_value");
    assertNothingWritten(before);
  }

  @Test
  void aNewRateRebuildsTheTaxOfThatLineOnlyAndAsksOncePerRate() throws Exception {
    apply("{op:'setLine',index:0,taxRate:10}", "{op:'setLine',index:1,taxRate:10}");

    assertEquals("T10", lineAt(0).getJSONObject("tax").getString("id"));
    assertEquals("T10", lineAt(1).getJSONObject("tax").getString("id"));
    verify(lookups, times(1)).defaultTax(eq("LOC1"), any(),
        org.mockito.ArgumentMatchers.argThat(r -> r != null && r.compareTo(BigDecimal.TEN) == 0));
  }

  @Test
  void onlyTheLineWhoseRateChangedHasItsTaxRebuilt() throws Exception {
    apply("{op:'setLine',index:1,taxRate:10}");

    assertEquals("T21", lineAt(0).getJSONObject("tax").getString("id"));
    assertEquals("T10", lineAt(1).getJSONObject("tax").getString("id"));
  }

  @Test
  void aNullRateIsStoredAndItsTaxAskedWithoutRate() throws Exception {
    apply("{op:'setLine',index:0,taxRate:null}");

    assertTrue(lineAt(0).isNull("taxRate"));
    verify(lookups).defaultTax("LOC1", "2026-11-02", null);
    assertTrue(state.adjusted);
  }

  @Test
  void aTaxWithNoChosenCandidateIsNoTaxAtRate() throws Exception {
    when(lookups.defaultTax(any(), any(), any())).thenReturn(
        new TaxAnswer(true, null, List.of(new Tax("T4", "4%", new BigDecimal("4")))));

    apply("{op:'setLine',index:0,taxRate:33}");

    assertEquals("no_tax_at_rate", lineAt(0).getJSONObject("tax").getString("state"));
    assertEquals("T4", lineAt(0).getJSONObject("tax").getJSONArray("candidates")
        .getJSONObject(0).getString("id"));
  }

  @Test
  void anUnknownTaxAnswerIsUnknown() throws Exception {
    when(lookups.defaultTax(any(), any(), any())).thenReturn(new TaxAnswer(false, null, List.of()));

    apply("{op:'setLine',index:0,taxRate:33}");

    assertEquals("unknown", lineAt(0).getJSONObject("tax").getString("state"));
  }

  @Test
  void outOfRangeOrNonNumericValuesAreInvalidValueWithFieldAndIndex() throws Exception {
    String before = commit();
    String[][] bad = {
        { "taxRate", "101" }, { "taxRate", "-1" }, { "discount", "100.01" }, { "discount", "-1" },
        { "quantity", "'12'" }, { "quantity", "1e10" }, { "unitPrice", "-1e10" },
        { "quantity", "true" }, { "description", "5" } };
    for (String[] pair : bad) {
      NeoResponse response = apply("{op:'setLine',index:1," + pair[0] + ":" + pair[1] + "}");
      assertRefusal(response, 422, "invalid_value");
      JSONObject error = response.getBody().getJSONObject("error");
      assertEquals(pair[0], error.getString("field"));
      assertEquals(1, error.getInt("index"));
    }
    assertNothingWritten(before);
  }

  @Test
  void theBoundsThemselvesAreAccepted() throws Exception {
    assertSaved(apply("{op:'setLine',index:0,taxRate:100,discount:100}"));
    assertSaved(apply("{op:'setLine',index:0,taxRate:0,discount:0}"));

    assertEquals(0, lineAt(0).getDouble("taxRate"), 0);
    assertFalse(lineAt(0).has("discount"));
  }

  @Test
  void aDiscountPercentLowersTheLineAndTheTotal() throws Exception {
    apply("{op:'setLine',index:0,discount:10}");

    assertEquals(10, lineAt(0).getDouble("discount"), 0);
    // unit 9.000000, net 90.00 + 40.00 = 130.00, tax 27.30
    assertEquals(157.3, header().getDouble("totalAmount"), 0.0001);
    assertTrue(state.adjusted);
  }

  @Test
  void aDiscountIsStoredWithFourDecimals() throws Exception {
    apply("{op:'setLine',index:0,discount:33.33333}");

    assertEquals(33.3333, lineAt(0).getDouble("discount"), 0);
  }

  @Test
  void anAbsentDiscountEqualsZeroAndNullOrZeroIsNoChange() throws Exception {
    String before = commit();

    apply("{op:'setLine',index:0,discount:null}");
    apply("{op:'setLine',index:0,discount:0}");
    apply("{op:'setLine',index:0,discount:0.00001}");

    assertNothingWritten(before);
    assertFalse(lineAt(0).has("discount"));
  }

  @Test
  void removingAStoredDiscountDropsTheKeyAndMarks() throws Exception {
    use(doc()).getJSONArray("lines").getJSONObject(0).put("discount", 10);

    apply("{op:'setLine',index:0,discount:null}");

    assertFalse(lineAt(0).has("discount"));
    assertTrue(state.adjusted);
    assertEquals(169.4, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void aTenAndATenPointZeroDiscountAreTheSameValue() throws Exception {
    use(doc()).getJSONArray("lines").getJSONObject(0).put("discount", 10);
    String before = commit();

    apply("{op:'setLine',index:0,discount:10.0000}");

    assertNothingWritten(before);
  }

  @Test
  void theDescriptionIsCleanedCappedAndNeverRematchesTheProduct() throws Exception {
    apply("{op:'setLine',index:0,description:'  <b>Tornillo</b>\\t M8\\n" + "z".repeat(300) + "'}");

    String description = lineAt(0).getString("description");
    assertTrue(description.startsWith("<b>Tornillo</b> M8 z"));
    assertEquals(200, description.length());
    assertEquals("linked", lineAt(0).getJSONObject("product").getString("state"));
    assertEquals("P1", lineAt(0).getJSONObject("product").getString("id"));
    verify(lookups, never()).productCandidates(any(), anyInt());
    assertTrue(state.adjusted);
  }

  @Test
  void aSameDescriptionIsNoChange() throws Exception {
    String before = commit();

    apply("{op:'setLine',index:0,description:' Tornillo '}");

    assertNothingWritten(before);
  }

  @Test
  void aLineThatDoesNotExistIsLineNotFound() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'setLine',index:9,quantity:1}");

    assertRefusal(response, 422, "line_not_found");
    assertEquals(9, response.getBody().getJSONObject("error").getInt("index"));
    assertNothingWritten(before);
  }

  // ------------------------------------------------------------------ atomicity

  @Test
  void aFailingOperationDiscardsTheEarlierOnesOfTheRequest() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',documentNo:'FC-2'}",
        "{op:'setLine',index:0,quantity:99}", "{op:'setLine',index:9,quantity:1}");

    assertRefusal(response, 422, "line_not_found");
    assertNothingWritten(before);
    verify(row, never()).setAdjusted(true);
    verify(row, never()).setStatus(anyString());
  }

  @Test
  void anInvalidValueAfterAValidOperationAlsoWritesNothing() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'addLine'}", "{op:'setLine',index:0,taxRate:500}");

    assertRefusal(response, 422, "invalid_value");
    assertNothingWritten(before);
  }

  @Test
  void theOperationsApplyInOrderOnTheWorkingCopy() throws Exception {
    assertSaved(apply("{op:'addLine'}", "{op:'setLine',index:2,description:'Nueva',quantity:3,"
        + "unitPrice:5}", "{op:'removeLine',index:0}"));

    JSONArray lines = saved().getJSONArray("lines");
    assertEquals(2, lines.length());
    assertEquals(1, lines.getJSONObject(0).getInt("index"));
    assertEquals("Nueva", lines.getJSONObject(1).getString("description"));
  }

  // ------------------------------------------------------------------ addLine / removeLine

  @Test
  void addLineTakesTheNextIndexTheRateOfTheLastLineAndAPendingProduct() throws Exception {
    use(doc()).getJSONArray("lines").getJSONObject(1).put("taxRate", 10);

    assertSaved(apply("{op:'addLine'}"));

    JSONObject added = lineAt(2);
    assertEquals(2, added.getInt("index"));
    assertEquals("", added.getString("description"));
    assertEquals(1, added.getDouble("quantity"), 0);
    assertEquals(0, added.getDouble("unitPrice"), 0);
    assertEquals(10, added.getDouble("taxRate"), 0);
    assertFalse(added.has("discount"));
    assertEquals("none", added.getJSONObject("product").getString("state"));
    assertEquals("T10", added.getJSONObject("tax").getString("id"));
    assertTrue(state.adjusted);
    // it needs a product before the document can be reviewed
    assertEquals("ERROR", state.status);
    assertTrue(saved().getJSONObject("validation").getJSONArray("missing").toString()
        .contains("line[2].product"));
  }

  @Test
  void addLineAfterALineWithoutRateTakesTheVendorDefaultTaxAndItsRate() throws Exception {
    use(doc()).getJSONArray("lines").getJSONObject(1).put("taxRate", JSONObject.NULL);

    apply("{op:'addLine'}");

    assertEquals(4, lineAt(2).getDouble("taxRate"), 0);
    assertEquals("TDEF", lineAt(2).getJSONObject("tax").getString("id"));
    verify(lookups).defaultTax("LOC1", "2026-11-02", null);
  }

  @Test
  void addLineOnADocumentWithoutLinesStartsAtZeroWithTheVendorDefault() throws Exception {
    use(doc()).put("lines", new JSONArray());

    apply("{op:'addLine'}");

    assertEquals(0, lineAt(0).getInt("index"));
    assertEquals(4, lineAt(0).getDouble("taxRate"), 0);
  }

  @Test
  void addLineWithoutAVendorAddressLeavesTheTaxPendingAndNoRate() throws Exception {
    JSONObject document = use(doc());
    document.put("lines", new JSONArray());
    document.getJSONObject("header").getJSONObject("vendor").put("addressState", "MISSING")
        .put("locationId", JSONObject.NULL);

    apply("{op:'addLine'}");

    assertEquals("pending_vendor", lineAt(0).getJSONObject("tax").getString("state"));
    assertTrue(lineAt(0).isNull("taxRate"));
    verify(lookups, never()).defaultTax(any(), any(), any());
  }

  @Test
  void aHundredLinesIsTheCapAndTheNextOneIsRefused() throws Exception {
    JSONObject document = use(doc());
    JSONArray lines = new JSONArray();
    for (int i = 0; i < 99; i++) {
      lines.put(op(line(i, "L" + i, 1, 1)));
    }
    document.put("lines", lines);

    assertSaved(apply("{op:'addLine'}"));
    assertEquals(100, saved().getJSONArray("lines").length());
    String before = commit();

    NeoResponse response = apply("{op:'addLine'}");

    assertRefusal(response, 422, "too_many_lines");
    assertEquals(100, response.getBody().getJSONObject("error").getInt("max"));
    assertEquals(before, state.currentData);
  }

  @Test
  void theIndexIsStableAfterRemovingAndAddingALine() throws Exception {
    assertSaved(apply("{op:'removeLine',index:0}"));
    assertEquals(1, lineAt(0).getInt("index"));

    assertSaved(apply("{op:'addLine'}"));

    JSONArray lines = saved().getJSONArray("lines");
    assertEquals(1, lines.getJSONObject(0).getInt("index"));
    assertEquals(2, lines.getJSONObject(1).getInt("index"));
  }

  @Test
  void linesWithoutAnIndexGetTheirPositionBeforeTheOperationsRun() throws Exception {
    JSONObject document = use(doc());
    document.getJSONArray("lines").getJSONObject(0).remove("index");
    document.getJSONArray("lines").getJSONObject(1).remove("index");

    assertSaved(apply("{op:'setLine',index:1,quantity:5}"));

    assertEquals(0, lineAt(0).getInt("index"));
    assertEquals(5, lineAt(1).getDouble("quantity"), 0);
  }

  @Test
  void removeLineRecomputesTheTotalAndAlwaysMarks() throws Exception {
    assertSaved(apply("{op:'removeLine',index:1}"));

    assertEquals(1, saved().getJSONArray("lines").length());
    // 10 x 10 + 21 % = 121
    assertEquals(121, header().getDouble("totalAmount"), 0.0001);
    assertTrue(state.adjusted);
  }

  @Test
  void removingEveryLineLeavesAnInvalidDocumentWithATotalOfZero() throws Exception {
    apply("{op:'removeLine',index:0}", "{op:'removeLine',index:1}");

    assertEquals(0, header().getDouble("totalAmount"), 0);
    assertEquals("ERROR", state.status);
    assertTrue(saved().getJSONObject("validation").getJSONArray("missing").toString()
        .contains("lines"));
  }

  @Test
  void removingALineThatDoesNotExistIsLineNotFound() throws Exception {
    assertRefusal(apply("{op:'removeLine',index:7}"), 422, "line_not_found");
  }

  // ------------------------------------------------------------------ totals

  @Test
  void aPrintedTotalNeverChanges() throws Exception {
    use(doc()).getJSONObject("header").put("totalSource", "printed").put("totalAmount", 200);

    apply("{op:'setLine',index:0,quantity:12}");

    assertEquals(200, header().getDouble("totalAmount"), 0);
    assertEquals("printed", header().getString("totalSource"));
  }

  @Test
  void theTotalUsesTheGoRoundingOrderAndAHalfCentLine() throws Exception {
    use(doc()).put("lines", new JSONArray());

    apply("{op:'addLine'}", "{op:'setLine',index:0,quantity:48324,unitPrice:0.2771,taxRate:0,"
        + "discount:77.1721}");

    // the real GO rule gives 3056.78 (the single-rounding formula would give 3056.79)
    assertEquals(3056.78, header().getDouble("totalAmount"), 0.00001);
  }

  // ------------------------------------------------------------------ selectVendor

  @Test
  void selectVendorLinksItAndRebuildsTheTaxesAndDuplicatesForItsAddress() throws Exception {
    assertSaved(apply("{op:'selectVendor',id:'V2'}"));

    JSONObject vendor = header().getJSONObject("vendor");
    assertEquals("linked", vendor.getString("state"));
    assertEquals("manual", vendor.getString("matchedBy"));
    assertEquals("V2", vendor.getString("id"));
    assertEquals("Beta", vendor.getString("name"));
    assertEquals("PRESENT", vendor.getString("addressState"));
    assertEquals("LOC2", vendor.getString("locationId"));
    assertEquals("V9", vendor.getJSONArray("candidates").getJSONObject(0).getString("id"));
    assertEquals("ACME SL", vendor.getJSONObject("extracted").getString("name"));
    verify(lookups, times(1)).defaultTax(eq("LOC2"), eq("2026-11-02"), any());
    verify(lookups).duplicates("V2", "FC-1");
    assertTrue(state.adjusted);
  }

  @Test
  void reselectingTheLinkedVendorIsANoOp() throws Exception {
    String before = commit();

    assertSaved(apply("{op:'selectVendor',id:'V1'}"));

    assertNothingWritten(before);
    verify(lookups, never()).vendorById(anyString());
  }

  @Test
  void anUnknownVendorIsRefusedAndNothingIsWritten() throws Exception {
    String before = commit();

    assertRefusal(apply("{op:'selectVendor',id:'NOPE'}"), 422, "unknown_vendor");
    assertNothingWritten(before);
  }

  @Test
  void withoutLookupsEveryResolutionIsUnknown() throws Exception {
    lookupsAvailable = false;

    assertRefusal(apply("{op:'selectVendor',id:'V2'}"), 422, "unknown_vendor");
    assertRefusal(apply("{op:'selectProduct',index:0,id:'P2'}"), 422, "unknown_product");
    assertRefusal(apply("{op:'newProduct',index:0,categoryId:'C1'}"), 422, "unknown_category");
    assertRefusal(apply("{op:'newProduct',index:0,uomId:'U1'}"), 422, "unknown_uom");
  }

  @Test
  void aVendorWithoutAddressLeavesTheTaxesPendingAndRaisesTheNotice() throws Exception {
    apply("{op:'selectVendor',id:'V3'}");

    JSONObject vendor = header().getJSONObject("vendor");
    assertEquals("MISSING", vendor.getString("addressState"));
    assertTrue(vendor.isNull("locationId"));
    assertEquals("pending_vendor", lineAt(0).getJSONObject("tax").getString("state"));
    assertTrue(saved().getJSONArray("notices").toString().contains("vendor_address_missing"));

    apply("{op:'selectVendor',id:'V2'}");

    assertFalse(saved().getJSONArray("notices").toString().contains("vendor_address_missing"));
    assertEquals("T21", lineAt(0).getJSONObject("tax").getString("id"));
  }

  @Test
  void selectingAVendorOverAnAmbiguousOneMarksAndCompletesTheDocument() throws Exception {
    JSONObject vendor = use(doc()).getJSONObject("header").getJSONObject("vendor");
    vendor.put("state", "ambiguous").remove("id");
    state.status = "ERROR";
    state.errorCode = "MISSING_FIELDS";

    apply("{op:'selectVendor',id:'V2'}");

    assertEquals("PENDING_REVIEW", state.status);
    assertNull(state.errorCode);
    assertTrue(state.adjusted);
    verify(row).setBusinessPartner(null);
  }

  // ------------------------------------------------------------------ duplicates

  @Test
  void aChangedNumberAsksTheDuplicatesOfTheLinkedVendor() throws Exception {
    when(lookups.duplicates("V1", "FC-2")).thenReturn(new Duplicates(true,
        List.of(new Duplicate("INV9", "FC-2"))));

    apply("{op:'setHeader',documentNo:'FC-2'}");

    JSONObject duplicate = header().getJSONObject("duplicate");
    assertEquals("found", duplicate.getString("state"));
    assertEquals("INV9", duplicate.getJSONArray("invoices").getJSONObject(0).getString("id"));
    assertEquals("FC-2", duplicate.getJSONArray("invoices").getJSONObject(0)
        .getString("documentNo"));
  }

  @Test
  void anUnknownDuplicateCheckRaisesItsNotice() throws Exception {
    when(lookups.duplicates(anyString(), anyString())).thenReturn(new Duplicates(false,
        List.of()));

    apply("{op:'setHeader',documentNo:'FC-2'}");

    assertEquals("unknown", header().getJSONObject("duplicate").getString("state"));
    assertTrue(saved().getJSONArray("notices").toString().contains("duplicate_check_unknown"));
  }

  @Test
  void aClearedNumberAsksNothingAndAnswersNone() throws Exception {
    apply("{op:'setHeader',documentNo:''}");

    verify(lookups, never()).duplicates(anyString(), anyString());
    assertEquals("none", header().getJSONObject("duplicate").getString("state"));
  }

  @Test
  void aVendorThatIsNotLinkedIsNotAskedForDuplicates() throws Exception {
    JSONObject vendor = use(doc()).getJSONObject("header").getJSONObject("vendor");
    vendor.put("state", "none");

    apply("{op:'setHeader',documentNo:'FC-2'}");

    verify(lookups, never()).duplicates(anyString(), anyString());
  }

  @Test
  void theInboxDuplicatesAreRecheckedWithTheirNotice() throws Exception {
    inboxFound = new JSONArray().put(op("{id:'R7',fileName:'x.pdf'}"));

    apply("{op:'setHeader',documentNo:'FC-2'}");

    assertEquals("R7", header().getJSONObject("duplicate").getJSONArray("inbox")
        .getJSONObject(0).getString("id"));
    assertTrue(saved().getJSONArray("notices").toString().contains("duplicate_in_inbox"));

    inboxFound = new JSONArray();
    apply("{op:'setHeader',documentNo:'FC-3'}");

    assertFalse(saved().getJSONArray("notices").toString().contains("duplicate_in_inbox"));
  }

  @Test
  void theInboxDuplicateCheckIsLimitedToTheOrganizationsTheRoleCanRead() throws Exception {
    apply("{op:'setHeader',documentNo:'FC-9'}");

    duplicates.verify(() -> InvoiceInboxDuplicates.find(any(), any(),
        eq(java.util.List.of(READABLE_ORG))));
  }

  // ------------------------------------------------------------------ tax by id

  private static final String CHOSEN_T10 = "{state:'resolved',matchedBy:'manual',id:'T10',rate:10}";

  private void chooseT10OnLine0() throws Exception {
    JSONObject line = use(doc()).getJSONArray("lines").getJSONObject(0);
    line.put("tax", op(CHOSEN_T10)).put("taxRate", 10);
  }

  @Test
  void aTaxChosenByIdWinsOverThePrintedRateAndMarks() throws Exception {
    assertSaved(apply("{op:'setLine',index:0,taxId:'T10'}"));

    JSONObject tax = lineAt(0).getJSONObject("tax");
    assertEquals("T10", tax.getString("id"));
    assertEquals("resolved", tax.getString("state"));
    assertEquals("manual", tax.getString("matchedBy"));
    assertEquals(10, tax.getDouble("rate"), 0);
    assertFalse(tax.has("name"), "the name is never stored");
    assertEquals(10, lineAt(0).getDouble("taxRate"), 0, "the line follows the chosen tax");
    assertTrue(state.adjusted);
    // 100 at 10 % and 40 at 21 %
    assertEquals(158.4, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void anUnknownTaxIsRefusedWithTheLineIndex() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'setLine',index:1,taxId:'NOPE'}");

    assertRefusal(response, 422, "unknown_tax");
    assertEquals(1, response.getBody().getJSONObject("error").getInt("index"));
    assertEquals(before, state.currentData);
  }

  @Test
  void choosingTheTaxAlreadyChosenWritesNothing() throws Exception {
    chooseT10OnLine0();

    assertSaved(apply("{op:'setLine',index:0,taxId:'T10'}"));

    verify(dal, never()).save(any());
    assertFalse(state.adjusted);
  }

  @Test
  void choosingTheTaxTheServerResolvedOnlyPinsItWithoutMarking() throws Exception {
    apply("{op:'setLine',index:0,taxId:'T21'}");

    assertEquals("manual", lineAt(0).getJSONObject("tax").getString("matchedBy"));
    assertFalse(state.adjusted);
  }

  @Test
  void nullDropsTheChosenTaxAndTheServerResolvesItAgain() throws Exception {
    chooseT10OnLine0();

    apply("{op:'setLine',index:0,taxId:null}");

    JSONObject tax = lineAt(0).getJSONObject("tax");
    assertEquals("T10", tax.getString("id"), "resolved again from the rate that was left");
    assertFalse(tax.has("matchedBy"));
    assertTrue(state.adjusted);
  }

  @Test
  void aChosenTaxSurvivesAVendorChangeWhileItIsStillValid() throws Exception {
    chooseT10OnLine0();

    apply("{op:'selectVendor',id:'V2'}");

    assertEquals("manual", lineAt(0).getJSONObject("tax").getString("matchedBy"));
    assertEquals("T10", lineAt(0).getJSONObject("tax").getString("id"));
  }

  @Test
  void aChosenTaxThatNoLongerPassesTheRuleIsResolvedAgainWhenTheDateChanges() throws Exception {
    chooseT10OnLine0();
    when(lookups.taxById(eq("T10"), eq("2020-01-01"))).thenReturn(Optional.empty());

    apply("{op:'setHeader',invoiceDate:'2020-01-01'}");

    assertFalse(lineAt(0).getJSONObject("tax").has("matchedBy"));
  }

  @Test
  void aTaxIdOfTheWrongTypeIsAnInvalidRequest() throws Exception {
    assertRefusal(apply("{op:'setLine',index:0,taxId:5}"), 400, "invalid_request");
  }

  @Test
  void aTypedRateThatChangesDropsAChosenTaxAndTheTaxIsResolvedByRateAgain() throws Exception {
    chooseT10OnLine0();

    apply("{op:'setLine',index:0,taxRate:5}");

    JSONObject tax = lineAt(0).getJSONObject("tax");
    assertFalse(tax.has("matchedBy"), "no longer chosen");
    assertEquals("T5", tax.getString("id"), "resolved from the typed rate");
    assertEquals(5, lineAt(0).getDouble("taxRate"), 0);
    assertTrue(state.adjusted);
  }

  @Test
  void aTypedRateEqualToTheStoredOneKeepsTheChosenTaxAndWritesNothing() throws Exception {
    chooseT10OnLine0();

    assertSaved(apply("{op:'setLine',index:0,taxRate:10}"));

    assertEquals("manual", lineAt(0).getJSONObject("tax").getString("matchedBy"));
    verify(dal, never()).save(any());
    assertFalse(state.adjusted);
  }

  @Test
  void aTaxIdAndAChangedRateInOneOperationLetTheTaxIdWin() throws Exception {
    apply("{op:'setLine',index:0,taxRate:5,taxId:'T10'}");

    JSONObject tax = lineAt(0).getJSONObject("tax");
    assertEquals("T10", tax.getString("id"));
    assertEquals("manual", tax.getString("matchedBy"));
    assertEquals(10, lineAt(0).getDouble("taxRate"), 0, "the line follows the chosen tax");
    assertEquals(10, tax.getDouble("rate"), 0);
    // 100 at 10 % and 40 at 21 %
    assertEquals(158.4, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void aTaxIdAlreadyChosenAndAChangedRateInOneOperationStillLetTheTaxIdWin() throws Exception {
    chooseT10OnLine0();

    // The description change makes the request effective: a request that changes nothing writes
    // nothing, and the arranged document carries a stale seeded total (169.4) that only a recompute
    // corrects. The typed rate must not reach the stored line nor the totals.
    apply("{op:'setLine',index:0,description:'x',taxRate:5,taxId:'T10'}");

    JSONObject tax = lineAt(0).getJSONObject("tax");
    assertEquals("T10", tax.getString("id"));
    assertEquals("manual", tax.getString("matchedBy"));
    assertEquals(10, lineAt(0).getDouble("taxRate"), 0,
        "the line's rate must be the chosen tax's, as the totals read it first");
    // 100 at 10 % and 40 at 21 %
    assertEquals(158.4, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void aTypedRateAndTheSameChosenTaxIdWriteNothingAndDoNotMark() throws Exception {
    chooseT10OnLine0();

    assertSaved(apply("{op:'setLine',index:0,taxRate:5,taxId:'T10'}"));

    verify(dal, never()).save(any());
    assertFalse(state.adjusted);
    assertEquals(10, lineAt(0).getDouble("taxRate"), 0);
  }

  @Test
  void pinningTheServerResolvedTaxMakesTheLineRateFollowIt() throws Exception {
    JSONObject line = use(doc()).getJSONArray("lines").getJSONObject(0);
    line.put("taxRate", 21.5);

    apply("{op:'setLine',index:0,taxId:'T21'}");

    assertEquals(21, lineAt(0).getDouble("taxRate"), 0);
    assertEquals("manual", lineAt(0).getJSONObject("tax").getString("matchedBy"));
    assertTrue(state.adjusted, "the stored rate changed");
  }

  @Test
  void aNullTaxIdOnATaxTheUserNeverChoseIsANoOp() throws Exception {
    String before = commit();

    assertSaved(apply("{op:'setLine',index:0,taxId:null}"));

    assertEquals("T21", lineAt(0).getJSONObject("tax").getString("id"));
    assertFalse(state.adjusted);
    verify(dal, never()).save(any());
    assertEquals(before, state.currentData);
  }

  @Test
  void theTaxRuleIsAskedWithTheDocumentDateOrNullWhenThereIsNone() throws Exception {
    apply("{op:'setLine',index:0,taxId:'T10'}");
    verify(lookups).taxById("T10", "2026-11-02");

    use(doc()).getJSONObject("header").put("invoiceDate", JSONObject.NULL);
    apply("{op:'setLine',index:1,taxId:'T10'}");
    verify(lookups).taxById("T10", null);
  }

  @Test
  void anUnknownTaxInALaterOperationDiscardsTheEarlierOnesToo() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'setLine',index:0,quantity:3}",
        "{op:'setLine',index:1,taxId:'NOPE'}");

    assertRefusal(response, 422, "unknown_tax");
    assertEquals(1, response.getBody().getJSONObject("error").getInt("index"));
    assertNothingWritten(before);
  }

  @Test
  void aTaxIdWithoutLookupsIsUnknownTax() throws Exception {
    lookupsAvailable = false;

    assertRefusal(apply("{op:'setLine',index:0,taxId:'T10'}"), 422, "unknown_tax");
  }

  @Test
  void aBlankOrTooLongTaxIdIsAnInvalidRequest() throws Exception {
    assertRefusal(apply("{op:'setLine',index:0,taxId:''}"), 400, "invalid_request");
    assertRefusal(apply("{op:'setLine',index:0,taxId:'   '}"), 400, "invalid_request");
    assertRefusal(apply("{op:'setLine',index:0,taxId:'" + "T".repeat(65) + "'}"), 400,
        "invalid_request");
    assertRefusal(apply("{op:'setLine',index:0,taxId:true}"), 400, "invalid_request");
    assertRefusal(apply("{op:'setLine',index:0,taxId:{}}"), 400, "invalid_request");
  }

  @Test
  void aTaxWithoutARateIsStoredWithoutOneAndTheLineAddsToTheBaseOnly() throws Exception {
    when(lookups.taxById(eq("TEX"), any())).thenReturn(
        Optional.of(new Tax("TEX", "Exempt", null)));

    apply("{op:'setLine',index:0,taxId:'TEX'}");

    assertEquals("TEX", lineAt(0).getJSONObject("tax").getString("id"));
    assertTrue(lineAt(0).getJSONObject("tax").isNull("rate"));
    assertTrue(lineAt(0).isNull("taxRate"));
    // 100 untaxed and 40 at 21 %
    assertEquals(148.4, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void aChosenTaxGetsTheRoundingModeOfItsTaxStampedAndTheTotalFollowsIt() throws Exception {
    when(lookups.taxDocAmountModes(any())).thenReturn(java.util.Map.of("T10", "L"));
    use(doc()).getJSONArray("lines").getJSONObject(0).put("quantity", 1).put("unitPrice", 0.25);
    use(pending).getJSONArray("lines").getJSONObject(1).put("quantity", 1).put("unitPrice", 0.25);
    pending.getJSONArray("lines").getJSONObject(1).put("tax", op(CHOSEN_T10)).put("taxRate", 10);

    apply("{op:'setLine',index:0,taxId:'T10'}");

    assertEquals("L", lineAt(0).getJSONObject("tax").getString("docTaxAmount"));
    assertEquals("L", lineAt(1).getJSONObject("tax").getString("docTaxAmount"));
    // two lines of 0.25 at 10 %, per line round2(0.025) = 0.03 twice: 0.50 + 0.06
    assertEquals(0.56, header().getDouble("totalAmount"), 0.0001);
  }

  @Test
  void aChosenTaxThatNoLongerPassesTheRuleAfterAVendorChangeIsResolvedAgain() throws Exception {
    chooseT10OnLine0();
    when(lookups.taxById(eq("T10"), any())).thenReturn(Optional.empty());

    apply("{op:'selectVendor',id:'V2'}");

    JSONObject tax = lineAt(0).getJSONObject("tax");
    assertFalse(tax.has("matchedBy"));
    assertEquals("T10", tax.getString("id"), "resolved again from the line's rate (10)");
  }

  @Test
  void aChosenTaxSurvivesAChangeOfTheDateWhileItStillPassesTheRule() throws Exception {
    chooseT10OnLine0();

    apply("{op:'setHeader',invoiceDate:'2026-12-01'}");

    assertEquals("manual", lineAt(0).getJSONObject("tax").getString("matchedBy"));
    verify(lookups).taxById("T10", "2026-12-01");
  }

  @Test
  void aChangeOfAnythingElseDoesNotRecheckDuplicates() throws Exception {
    apply("{op:'setLine',index:0,quantity:3}");

    verify(lookups, never()).duplicates(anyString(), anyString());
    duplicates.verify(() -> InvoiceInboxDuplicates.find(any(), any(), any()), never());
  }

  // ------------------------------------------------------------------ newVendor

  private void useVendor(String vendorJson) throws Exception {
    use(doc()).getJSONObject("header").put("vendor", op(vendorJson));
  }

  @Test
  void anUnmodifiedAltaFromAnAmbiguousVendorDoesNotMark() throws Exception {
    useVendor("{state:'ambiguous',candidates:[{id:'V9',name:'Other'}],"
        + "extracted:{name:'ACME SL',taxId:'B1'}}");

    assertSaved(apply("{op:'newVendor'}"));

    JSONObject vendor = header().getJSONObject("vendor");
    assertEquals("new", vendor.getString("state"));
    assertEquals("UNKNOWN", vendor.getString("addressState"));
    assertTrue(vendor.isNull("locationId"));
    assertFalse(vendor.has("id"));
    assertFalse(vendor.has("matchedBy"));
    assertEquals("V9", vendor.getJSONArray("candidates").getJSONObject(0).getString("id"));
    assertEquals("ACME SL", vendor.getJSONObject("extracted").getString("name"));
    assertEquals("pending_vendor", lineAt(0).getJSONObject("tax").getString("state"));
    assertWritten();
    assertFalse(state.adjusted);
  }

  @Test
  void anAltaWithFieldsEqualToTheExtractedOnesFromNoneDoesNotMark() throws Exception {
    useVendor("{state:'none',candidates:[],extracted:{name:'ACME SL',taxId:'B1',city:'Madrid'}}");

    apply("{op:'newVendor',fields:{name:'ACME SL',city:' Madrid '}}");

    assertEquals("new", header().getJSONObject("vendor").getString("state"));
    assertFalse(state.adjusted);
  }

  @Test
  void anAltaWithAChangedFieldMarksAndMergesTheRest() throws Exception {
    useVendor("{state:'none',candidates:[],extracted:{name:'ACME SL',taxId:'B1'}}");

    apply("{op:'newVendor',fields:{name:'ACME SA',email:'a@acme.es'}}");

    JSONObject extracted = header().getJSONObject("vendor").getJSONObject("extracted");
    assertEquals("ACME SA", extracted.getString("name"));
    assertEquals("B1", extracted.getString("taxId"));
    assertEquals("a@acme.es", extracted.getString("email"));
    assertTrue(state.adjusted);
    verify(row).setExtractedName("ACME SA");
  }

  @Test
  void anAltaOverAnAutoLinkedVendorMarksEvenWithoutFields() throws Exception {
    assertSaved(apply("{op:'newVendor'}"));

    assertEquals("new", header().getJSONObject("vendor").getString("state"));
    assertTrue(state.adjusted);
    verify(row).setBusinessPartner(null);
  }

  @Test
  void theAltaOnANewVendorUnmodifiedIsANoOp() throws Exception {
    useVendor("{state:'new',candidates:[],extracted:{name:'ACME SL',taxId:'B1'},"
        + "addressState:'UNKNOWN',locationId:null}");
    String before = commit();

    apply("{op:'newVendor'}");
    apply("{op:'newVendor',fields:{name:'ACME SL'}}");

    assertNothingWritten(before);
  }

  @Test
  void editingTheDataOfANewVendorWritesAndMarks() throws Exception {
    useVendor("{state:'new',candidates:[],extracted:{name:'ACME SL',taxId:'B1'},"
        + "addressState:'UNKNOWN',locationId:null}");

    apply("{op:'newVendor',fields:{postalCode:'28001'}}");

    assertEquals("28001", header().getJSONObject("vendor").getJSONObject("extracted")
        .getString("postalCode"));
    assertTrue(state.adjusted);
  }

  @Test
  void aVendorFieldIsCleanedAndMustBeAString() throws Exception {
    useVendor("{state:'none',candidates:[],extracted:{}}");

    apply("{op:'newVendor',fields:{name:'  ACME\\n  SL\\u200b '}}");
    assertEquals("ACME SL", header().getJSONObject("vendor").getJSONObject("extracted")
        .getString("name"));

    String before = commit();
    assertRefusal(apply("{op:'newVendor',fields:{taxId:123}}"), 422, "invalid_value");
    assertEquals(before, state.currentData);
  }

  @Test
  void theNewVendorHasTheCandidatesKeyEvenWhenItHadNone() throws Exception {
    useVendor("{state:'none',extracted:{name:'ACME SL',taxId:'B1'}}");

    apply("{op:'newVendor'}");

    assertEquals(0, header().getJSONObject("vendor").getJSONArray("candidates").length());
  }

  // ------------------------------------------------------------------ newVendor address (ETP-6361)

  private static final String SPAIN_VENDOR = "{state:'new',candidates:[],extracted:{name:'ACME SL',"
      + "taxId:'B1',countryName:'Spain'},addressState:'UNKNOWN',locationId:null}";

  private MockedStatic<com.etendoerp.go.featureflags.GoFeatureFlags> structuredFlag(boolean on,
      MockedStatic<com.etendoerp.go.common.GoAccountResolver> accounts) {
    accounts.when(com.etendoerp.go.common.GoAccountResolver::currentAccountEmail)
        .thenReturn("acme@example.com");
    MockedStatic<com.etendoerp.go.featureflags.GoFeatureFlags> flags =
        mockStatic(com.etendoerp.go.featureflags.GoFeatureFlags.class);
    flags.when(() -> com.etendoerp.go.featureflags.GoFeatureFlags.isEnabled(
        eq(com.etendoerp.go.featureflags.GoFeatureFlags.FLAG_STRUCTURED_ADDRESS_FOR_SEPA), any()))
        .thenReturn(on);
    return flags;
  }

  private void knowRegion(String id, String name, String countryId) {
    when(lookups.regionById(id)).thenReturn(Optional.of(new OcrLookups.RegionRef(id, name, countryId)));
  }

  @Test
  void theStructuredKeysAreStoredWhenTheFlagIsOn() throws Exception {
    useVendor(SPAIN_VENDOR);
    try (MockedStatic<com.etendoerp.go.common.GoAccountResolver> accounts =
        mockStatic(com.etendoerp.go.common.GoAccountResolver.class);
        MockedStatic<com.etendoerp.go.featureflags.GoFeatureFlags> flags = structuredFlag(true, accounts)) {
      assertSaved(apply("{op:'newVendor',fields:{buildingNumber:' 7B ',buildingName:'Torre Norte'}}"));
    }

    JSONObject extracted = header().getJSONObject("vendor").getJSONObject("extracted");
    assertEquals("7B", extracted.getString("buildingNumber"));
    assertEquals("Torre Norte", extracted.getString("buildingName"));
    assertTrue(state.adjusted);
  }

  @Test
  void theStructuredKeysAreIgnoredSilentlyWhenTheFlagIsOff() throws Exception {
    useVendor(SPAIN_VENDOR);
    try (MockedStatic<com.etendoerp.go.common.GoAccountResolver> accounts =
        mockStatic(com.etendoerp.go.common.GoAccountResolver.class);
        MockedStatic<com.etendoerp.go.featureflags.GoFeatureFlags> flags = structuredFlag(false, accounts)) {
      assertSaved(apply("{op:'newVendor',fields:{buildingNumber:'7B',buildingName:'Torre Norte'}}"));
    }

    JSONObject extracted = header().getJSONObject("vendor").getJSONObject("extracted");
    assertFalse(extracted.has("buildingNumber"));
    assertFalse(extracted.has("buildingName"));
    assertFalse(state.adjusted, "nothing was stored, so nothing was adjusted");
  }

  @Test
  void aStructuredValueLongerThanTheColumnIsRefused() throws Exception {
    useVendor(SPAIN_VENDOR);
    try (MockedStatic<com.etendoerp.go.common.GoAccountResolver> accounts =
        mockStatic(com.etendoerp.go.common.GoAccountResolver.class);
        MockedStatic<com.etendoerp.go.featureflags.GoFeatureFlags> flags = structuredFlag(true, accounts)) {
      assertRefusal(apply("{op:'newVendor',fields:{buildingNumber:'" + "1".repeat(17) + "'}}"), 422,
          "invalid_value");
      assertRefusal(apply("{op:'newVendor',fields:{buildingName:'" + "N".repeat(36) + "'}}"), 422,
          "invalid_value");
      assertSaved(apply("{op:'newVendor',fields:{buildingNumber:'" + "1".repeat(16)
          + "',buildingName:'" + "N".repeat(35) + "'}}"));
    }
  }

  @Test
  void aFlatAddressValueLongerThanItsColumnIsRefusedWithOrWithoutTheFlag() throws Exception {
    useVendor(SPAIN_VENDOR);
    assertRefusal(apply("{op:'newVendor',fields:{address:'" + "C".repeat(61) + "'}}"), 422,
        "invalid_value");
    assertRefusal(apply("{op:'newVendor',fields:{city:'" + "M".repeat(61) + "'}}"), 422,
        "invalid_value");
    assertRefusal(apply("{op:'newVendor',fields:{postalCode:'" + "1".repeat(11) + "'}}"), 422,
        "invalid_value");
    assertSaved(apply("{op:'newVendor',fields:{address:'" + "C".repeat(60) + "',city:'"
        + "M".repeat(60) + "',postalCode:'" + "1".repeat(10) + "'}}"));
  }

  @Test
  void address2IsStoredTrimmedWithOrWithoutTheFlag() throws Exception {
    for (boolean on : new boolean[] {false, true}) {
      useVendor(SPAIN_VENDOR);
      try (MockedStatic<com.etendoerp.go.common.GoAccountResolver> accounts =
          mockStatic(com.etendoerp.go.common.GoAccountResolver.class);
          MockedStatic<com.etendoerp.go.featureflags.GoFeatureFlags> flags = structuredFlag(on, accounts)) {
        assertSaved(apply("{op:'newVendor',fields:{address2:' Piso 2 '}}"));
      }

      assertEquals("Piso 2",
          header().getJSONObject("vendor").getJSONObject("extracted").getString("address2"), "flag " + on);
      assertTrue(state.adjusted);
    }
  }

  @Test
  void address2IsBoundedBySixtyCharacters() throws Exception {
    useVendor(SPAIN_VENDOR);
    assertRefusal(apply("{op:'newVendor',fields:{address2:'" + "B".repeat(61) + "'}}"), 422,
        "invalid_value");
    assertSaved(apply("{op:'newVendor',fields:{address2:'" + "B".repeat(60) + "'}}"));
    assertEquals(60,
        header().getJSONObject("vendor").getJSONObject("extracted").getString("address2").length());
  }

  @Test
  void aBlankAddress2ClearsIt() throws Exception {
    useVendor("{state:'new',candidates:[],extracted:{name:'ACME SL',taxId:'B1',countryName:'Spain',"
        + "address2:'Piso 2'},addressState:'UNKNOWN',locationId:null}");

    assertSaved(apply("{op:'newVendor',fields:{address2:'  '}}"));

    assertEquals("", header().getJSONObject("vendor").getJSONObject("extracted").optString("address2", ""));
    assertTrue(state.adjusted);
  }

  @Test
  void anUnknownVendorKeyIsStillRefusedNextToAddress2() throws Exception {
    useVendor(SPAIN_VENDOR);
    assertRefusal(apply("{op:'newVendor',fields:{address2:'Piso 2',address3:'x'}}"), 400, "invalid_request");
  }

  @Test
  void resendingAnUntouchedLongOcrAddressIsANoOpButNewLongInputIsRefused() throws Exception {
    String longAddress = "C".repeat(70);
    useVendor("{state:'new',candidates:[],extracted:{name:'ACME SL',taxId:'B1',address:'"
        + longAddress + "'},addressState:'UNKNOWN',locationId:null}");
    String before = commit();

    apply("{op:'newVendor',fields:{address:'" + longAddress + "'}}");

    assertNothingWritten(before);
    assertRefusal(apply("{op:'newVendor',fields:{address:'" + longAddress + "X'}}"), 422,
        "invalid_value");
  }

  @Test
  void aRegionOfTheCountryIsStoredWithItsNameWithoutTheFlag() throws Exception {
    useVendor(SPAIN_VENDOR);
    knowRegion("R_MD", "Madrid", "C_ES");
    when(lookups.countryIdByPrinted("Spain")).thenReturn(Optional.of("C_ES"));

    assertSaved(apply("{op:'newVendor',fields:{region:'R_MD'}}"));

    JSONObject extracted = header().getJSONObject("vendor").getJSONObject("extracted");
    assertEquals("R_MD", extracted.getString("region"));
    assertEquals("Madrid", extracted.getString("regionName"));
    assertTrue(state.adjusted);
  }

  @Test
  void anUnknownRegionIsRefusedWithItsOwnCode() throws Exception {
    useVendor(SPAIN_VENDOR);
    String before = commit();
    when(lookups.regionById("R_NO")).thenReturn(Optional.empty());

    NeoResponse response = apply("{op:'newVendor',fields:{region:'R_NO'}}");

    assertRefusal(response, 422, "unknown_region");
    assertEquals("region", response.getBody().getJSONObject("error").getString("field"));
    assertEquals(before, state.currentData);
  }

  @Test
  void aRegionOfAnotherCountryIsRefused() throws Exception {
    useVendor(SPAIN_VENDOR);
    knowRegion("R_PAR", "Paris", "C_FR");
    when(lookups.countryIdByPrinted("Spain")).thenReturn(Optional.of("C_ES"));

    assertRefusal(apply("{op:'newVendor',fields:{region:'R_PAR'}}"), 422, "region_country_mismatch");
  }

  @Test
  void aRegionWithACountryThatDoesNotResolveIsRefused() throws Exception {
    useVendor("{state:'new',candidates:[],extracted:{name:'ACME SL'},addressState:'UNKNOWN',"
        + "locationId:null}");
    knowRegion("R_MD", "Madrid", "C_ES");

    assertRefusal(apply("{op:'newVendor',fields:{region:'R_MD'}}"), 422, "region_country_mismatch");
  }

  @Test
  void theRegionIsValidatedAgainstTheCountryOfTheSamePatch() throws Exception {
    useVendor(SPAIN_VENDOR);
    knowRegion("R_PAR", "Paris", "C_FR");
    when(lookups.countryIdByPrinted("France")).thenReturn(Optional.of("C_FR"));

    assertSaved(apply("{op:'newVendor',fields:{countryName:'France',region:'R_PAR'}}"));

    JSONObject extracted = header().getJSONObject("vendor").getJSONObject("extracted");
    assertEquals("R_PAR", extracted.getString("region"));
    assertEquals("France", extracted.getString("countryName"));
  }

  @Test
  void anEmptyRegionClearsItAndIsNeverAValidationFailure() throws Exception {
    useVendor("{state:'new',candidates:[],extracted:{name:'ACME SL',countryName:'Spain',"
        + "region:'R_MD',regionName:'Madrid'},addressState:'UNKNOWN',locationId:null}");

    for (String cleared : new String[] { "''", "null", "'  '" }) {
      useVendor("{state:'new',candidates:[],extracted:{name:'ACME SL',countryName:'Spain',"
          + "region:'R_MD',regionName:'Madrid'},addressState:'UNKNOWN',locationId:null}");
      assertSaved(apply("{op:'newVendor',fields:{region:" + cleared + "}}"));

      JSONObject extracted = header().getJSONObject("vendor").getJSONObject("extracted");
      assertFalse(extracted.has("region"), cleared);
      assertFalse(extracted.has("regionName"), cleared);
      assertTrue(state.adjusted, cleared);
    }
    verify(lookups, never()).regionById(anyString());
  }

  @Test
  void clearingARegionThatWasNeverSetIsANoOp() throws Exception {
    useVendor(SPAIN_VENDOR);
    String before = commit();

    assertSaved(apply("{op:'newVendor',fields:{region:''}}"));

    assertNothingWritten(before);
  }

  @Test
  void changingTheCountryDropsAStoredRegionOfAnotherCountry() throws Exception {
    useVendor("{state:'new',candidates:[],extracted:{name:'ACME SL',countryName:'Spain',"
        + "region:'R_MD',regionName:'Madrid'},addressState:'UNKNOWN',locationId:null}");

    assertSaved(apply("{op:'newVendor',fields:{countryName:'France'}}"));

    JSONObject extracted = header().getJSONObject("vendor").getJSONObject("extracted");
    assertEquals("France", extracted.getString("countryName"));
    assertFalse(extracted.has("region"));
    assertFalse(extracted.has("regionName"));
  }

  // ------------------------------------------------------------------ newVendor tax id key

  private static final String KEYED_VENDOR = "{state:'new',candidates:[],extracted:{name:'ACME SL',"
      + "taxId:'B1',countryName:'Spain',taxIdKey:'1'},addressState:'UNKNOWN',locationId:null}";

  private JSONObject extractedVendor() throws Exception {
    return header().getJSONObject("vendor").getJSONObject("extracted");
  }

  @Test
  void aPickedTaxIdKeyIsStoredAndMarksTheDocument() throws Exception {
    useVendor(KEYED_VENDOR);

    assertSaved(apply("{op:'newVendor',fields:{taxIdKey:'4'}}"));

    assertEquals("4", extractedVendor().getString("taxIdKey"));
    assertTrue(state.adjusted);
  }

  @Test
  void aTaxIdKeyThatIsNotOneToSevenIsRefusedAndNothingIsStored() throws Exception {
    useVendor(KEYED_VENDOR);
    String before = commit();

    for (String bad : new String[] { "''", "'  '", "null", "'8'", "'0'", "'x'", "'12'" }) {
      NeoResponse response = apply("{op:'newVendor',fields:{taxIdKey:" + bad + "}}");

      assertEquals(422, response.getHttpStatus(), bad);
      assertEquals("invalid_value", response.getBody().getJSONObject("error").getString("code"), bad);
      assertEquals("taxIdKey", response.getBody().getJSONObject("error").getString("field"), bad);
    }
    assertNothingWritten(before);
  }

  @Test
  void resendingTheStoredTaxIdKeyIsANoOp() throws Exception {
    useVendor(KEYED_VENDOR);
    String before = commit();

    assertSaved(apply("{op:'newVendor',fields:{taxIdKey:'1'}}"));

    assertNothingWritten(before);
  }

  @Test
  void changingTheCountryMovesAKeyThatIsStillTheSuggestion() throws Exception {
    useVendor(KEYED_VENDOR);
    when(lookups.countryFactsByPrinted("Spain")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("ES", true)));
    when(lookups.countryFactsByPrinted("Argentina")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("AR", false)));

    assertSaved(apply("{op:'newVendor',fields:{countryName:'Argentina'}}"));

    assertEquals("Argentina", extractedVendor().getString("countryName"));
    assertEquals("4", extractedVendor().getString("taxIdKey"));
    assertTrue(state.adjusted);
  }

  @Test
  void changingTheTaxIdMovesAKeyThatIsStillTheSuggestion() throws Exception {
    useVendor(KEYED_VENDOR);
    when(lookups.countryFactsByPrinted("Spain")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("ES", true)));

    assertSaved(apply("{op:'newVendor',fields:{taxId:'DE811128135'}}"));

    assertEquals("2", extractedVendor().getString("taxIdKey"), "an EU VAT prefix under Spain");
  }

  @Test
  void aKeyThePersonSetIsNeverOverriddenByAChangedCountry() throws Exception {
    useVendor("{state:'new',candidates:[],extracted:{name:'ACME SL',taxId:'B1',countryName:'Spain',"
        + "taxIdKey:'3'},addressState:'UNKNOWN',locationId:null}");
    when(lookups.countryFactsByPrinted("Argentina")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("AR", false)));

    assertSaved(apply("{op:'newVendor',fields:{countryName:'Argentina'}}"));

    assertEquals("3", extractedVendor().getString("taxIdKey"));
    assertEquals("Argentina", extractedVendor().getString("countryName"));
  }

  @Test
  void aKeySentWithTheCountryIsThePersonsOwn() throws Exception {
    useVendor(KEYED_VENDOR);
    when(lookups.countryFactsByPrinted("Argentina")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("AR", false)));

    assertSaved(apply("{op:'newVendor',fields:{countryName:'Argentina',taxIdKey:'5'}}"));

    assertEquals("5", extractedVendor().getString("taxIdKey"));
  }

  @Test
  void aDocumentStoredWithoutTheKeyIsComparedAsTheSuggestion() throws Exception {
    useVendor(SPAIN_VENDOR);
    when(lookups.countryFactsByPrinted("Spain")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("ES", true)));
    String before = commit();

    assertSaved(apply("{op:'newVendor',fields:{taxIdKey:'1'}}"));

    assertNothingWritten(before);
  }

  @Test
  void aLegacyDocumentPickingAnotherKeyStoresItAndMarks() throws Exception {
    useVendor(SPAIN_VENDOR);
    when(lookups.countryFactsByPrinted("Spain")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("ES", true)));

    assertSaved(apply("{op:'newVendor',fields:{taxIdKey:'4'}}"));

    assertEquals("4", extractedVendor().getString("taxIdKey"));
    assertTrue(state.adjusted);
  }

  @Test
  void aLegacyDocumentChangingTheCountryStoresTheNewSuggestion() throws Exception {
    useVendor(SPAIN_VENDOR);
    when(lookups.countryFactsByPrinted("Spain")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("ES", true)));
    when(lookups.countryFactsByPrinted("France")).thenReturn(
        Optional.of(new OcrLookups.CountryFacts("FR", true)));

    assertSaved(apply("{op:'newVendor',fields:{countryName:'France'}}"));

    assertEquals("2", extractedVendor().getString("taxIdKey"));
  }

  // ------------------------------------------------------------------ selectProduct

  private void useProduct(int position, String productJson) throws Exception {
    use(doc()).getJSONArray("lines").getJSONObject(position).put("product", op(productJson));
  }

  @Test
  void selectProductLinksItKeepsTheCandidatesAndDropsTheNewBlock() throws Exception {
    useProduct(0, "{state:'new',id:null,candidates:[{id:'P3',name:'Prod3'}],new:{name:'x'}}");

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    JSONObject product = lineAt(0).getJSONObject("product");
    assertEquals("linked", product.getString("state"));
    assertEquals("manual", product.getString("matchedBy"));
    assertEquals("P2", product.getString("id"));
    assertEquals("Prod2", product.getString("name"));
    assertFalse(product.has("new"));
    assertEquals("P3", product.getJSONArray("candidates").getJSONObject(0).getString("id"));
    assertTrue(state.adjusted);
  }

  private static final String SIMILAR_HISTORY_PRODUCT = "{state:'linked',id:'P1',name:'Alquiler',"
      + "matchedBy:'history',historyMatch:'similar',candidates:[{id:'P3',name:'Prod3'}]}";

  @Test
  @DisplayName("ETP-6364: picking a product on a near-history link drops historyMatch: manual, no stale key, candidates kept")
  void selectProductOnASimilarHistoryLinkDropsHistoryMatch() throws Exception {
    useProduct(0, SIMILAR_HISTORY_PRODUCT);

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    JSONObject product = lineAt(0).getJSONObject("product");
    assertEquals("linked", product.getString("state"));
    assertEquals("manual", product.getString("matchedBy"));
    assertEquals("P2", product.getString("id"));
    assertFalse(product.has("historyMatch"));
    assertEquals("P3", product.getJSONArray("candidates").getJSONObject(0).getString("id"));
  }

  @Test
  @DisplayName("ETP-6364: re-selecting the near-history product itself is the no-op it always was: the stored product is untouched")
  void reselectingASimilarHistoryProductChangesNothing() throws Exception {
    useProduct(0, SIMILAR_HISTORY_PRODUCT);
    String before = commit();

    assertSaved(apply("{op:'selectProduct',index:0,id:'P1'}"));

    assertEquals("similar", lineAt(0).getJSONObject("product").getString("historyMatch"));
    assertEquals("history", lineAt(0).getJSONObject("product").getString("matchedBy"));
    assertEquals(before, commit());
  }

  @Test
  @DisplayName("ETP-6364: asking for a new product on a near-history link replaces it: state new, userCreated, no historyMatch, no matchedBy")
  void newProductOnASimilarHistoryLinkDropsHistoryMatch() throws Exception {
    useProduct(0, SIMILAR_HISTORY_PRODUCT);

    assertSaved(apply("{op:'newProduct',index:0,name:'Mine'}"));

    JSONObject product = lineAt(0).getJSONObject("product");
    assertEquals("new", product.getString("state"));
    assertTrue(product.isNull("id"));
    assertFalse(product.has("historyMatch"));
    assertFalse(product.has("matchedBy"));
    assertTrue(product.getBoolean("userCreated"));
    assertEquals("Mine", product.getJSONObject("new").getString("name"));
  }

  private JSONArray refreshedFromMemory() throws Exception {
    OcrLookups memory = mock(OcrLookups.class);
    List<String> descriptions = List.of("d0", "d1", "d2", "d3");
    when(memory.productHistory("V2", descriptions)).thenReturn(Optional.of(List.of(
        List.of(new HistoryProduct("H0", "Identical", 4)), List.of(), List.of(), List.of())));
    when(memory.productHistoryNear("V2", List.of("d1", "d2", "d3"))).thenReturn(Optional.of(List.of(
        List.of(new HistoryProduct("N1", "Near", 2)), List.of(), List.of())));
    when(memory.productCandidates(eq(descriptions), anyInt())).thenReturn(List.of(List.of(),
        List.of(), List.of(new OcrLookups.Candidate("C2", "d2", "100", "100", "exact")),
        List.of()));
    String stale = "{state:'linked',id:'OLD',matchedBy:'history',historyMatch:'similar'}";
    JSONArray lines = new JSONArray("[{index:0,product:" + stale + "},{index:1,product:" + stale
        + "},{index:2,product:" + stale + "},{index:3,product:" + stale + "}]");

    InvoiceInboxApplyRecompute.refreshSupplierProducts(memory, "V2", lines,
        "{line_items:[{description:'d0'},{description:'d1'},{description:'d2'},{description:'d3'}]}");
    return lines;
  }

  @Test
  @DisplayName("ETP-6364: a supplier change replaces the whole stale product: identical history, catalog exact and nothing carry no historyMatch; a near history carries similar")
  void aSupplierChangeNeverKeepsAStaleHistoryMatch() throws Exception {
    JSONArray lines = refreshedFromMemory();

    JSONObject identical = lines.getJSONObject(0).getJSONObject("product");
    assertEquals("H0", identical.getString("id"));
    assertEquals("history", identical.getString("matchedBy"));
    assertFalse(identical.has("historyMatch"));
    JSONObject near = lines.getJSONObject(1).getJSONObject("product");
    assertEquals("N1", near.getString("id"));
    assertEquals("history", near.getString("matchedBy"));
    assertEquals("similar", near.getString("historyMatch"));
    JSONObject exact = lines.getJSONObject(2).getJSONObject("product");
    assertEquals("C2", exact.getString("id"));
    assertEquals("exact", exact.getString("matchedBy"));
    assertFalse(exact.has("historyMatch"));
    JSONObject none = lines.getJSONObject(3).getJSONObject("product");
    assertEquals("ambiguous", none.getString("state"));
    assertFalse(none.has("historyMatch"));
    assertFalse(none.has("matchedBy"));
  }

  @Test
  void aChoiceAmongCandidatesOfAnAmbiguousProductMarks() throws Exception {
    useProduct(1, "{state:'ambiguous',id:null,candidates:[{id:'P2',name:'Prod2'}]}");

    apply("{op:'selectProduct',index:1,id:'P2'}");

    assertEquals("P2", lineAt(1).getJSONObject("product").getString("id"));
    assertTrue(state.adjusted);
  }

  @Test
  void reselectingTheLinkedProductIsANoOp() throws Exception {
    String before = commit();

    assertSaved(apply("{op:'selectProduct',index:0,id:'P1'}"));

    assertNothingWritten(before);
    verify(lookups, never()).productById(anyString());
  }

  @Test
  void anUnknownProductIsRefusedWithTheLineIndex() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'selectProduct',index:1,id:'NOPE'}");

    assertRefusal(response, 422, "unknown_product");
    assertEquals(1, response.getBody().getJSONObject("error").getInt("index"));
    assertNothingWritten(before);
  }

  @Test
  void selectProductOnAMissingLineIsLineNotFound() throws Exception {
    assertRefusal(apply("{op:'selectProduct',index:9,id:'P2'}"), 422, "line_not_found");
    assertRefusal(apply("{op:'newProduct',index:9}"), 422, "line_not_found");
  }

  // ------------------------------------------------------------------ manual line pricing (ETP-6051)

  /** Line 0 is a manual line (as {@code addLine} writes it) of a EUR document, price as given. */
  private void manualLine(double unitPrice, String productJson) throws Exception {
    JSONObject document = use(doc());
    document.getJSONObject("header").put("currencyId", "EUR").put("currencySource", "printed");
    document.getJSONArray("lines").getJSONObject(0).put("manual", true)
        .put("unitPrice", unitPrice).put("product", op(productJson));
    when(lookups.currencyById("EUR")).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("EUR", "EUR", "E", 2)));
  }

  private void priceListOf(String vendorId, String listId, boolean includesTax) {
    when(lookups.documentPriceList(vendorId)).thenReturn(Optional.of(
        new OcrLookups.PurchasePriceList(listId, includesTax)));
  }

  /** The organization currency every list price is read in, whatever the list's own currency. */
  private void organizationCurrencyIs(String currencyId) {
    when(lookups.organizationCurrencyId(any())).thenReturn(Optional.of(currencyId));
  }

  @Test
  void aManualLineWithNoPriceYetGetsThePriceOfTheDocumentList() throws Exception {
    manualLine(0, "{state:'none',candidates:[]}");
    organizationCurrencyIs("EUR");
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("12.5")));

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(12.5, lineAt(0).getDouble("unitPrice"), 0);
    assertEquals("P2", lineAt(0).getJSONObject("product").getString("id"));
    assertTrue(lineAt(0).getBoolean("manual"), "the marker stays");
    // the pricing itself adds no user mark: the flag is the selection's own, as without a price
    assertEquals(InvoiceInboxAdjustedPolicy.selection(false), state.adjusted);
  }

  @Test
  void theSameSelectionOnAListWithoutAPriceMarksExactlyTheSame() throws Exception {
    manualLine(0, "{state:'none',candidates:[]}");
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.empty());

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(0, lineAt(0).getDouble("unitPrice"), 0);
    assertEquals(InvoiceInboxAdjustedPolicy.selection(false), state.adjusted);
  }

  @Test
  void aManualLineAlwaysTakesTheListPriceOverATypedOne() throws Exception {
    manualLine(7, "{state:'none',candidates:[]}");
    organizationCurrencyIs("EUR");
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("12.5")));

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(12.5, lineAt(0).getDouble("unitPrice"), 0);
    assertTrue(lineAt(0).getBoolean("manual"), "the marker stays");
  }

  @Test
  void changingTheProductOfAManualLineRewritesThePriceOfThePreviousOne() throws Exception {
    manualLine(12.5, "{state:'linked',id:'P2',name:'Prod2',matchedBy:'manual',candidates:[]}");
    organizationCurrencyIs("EUR");
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P1")).thenReturn(Optional.of(new BigDecimal("4.25")));
    when(lookups.productById("P1")).thenReturn(Optional.of(new Party("P1", "Prod1")));

    assertSaved(apply("{op:'selectProduct',index:0,id:'P1'}"));

    assertEquals("P1", lineAt(0).getJSONObject("product").getString("id"));
    assertEquals(4.25, lineAt(0).getDouble("unitPrice"), 0);
  }

  @Test
  void aManualLineKeepsItsNonZeroPriceWhenTheListCannotGiveOne() throws Exception {
    // no price list at all
    manualLine(7, "{state:'none',candidates:[]}");
    when(lookups.documentPriceList("V1")).thenReturn(Optional.empty());
    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));
    assertEquals(7, lineAt(0).getDouble("unitPrice"), 0);

    // product absent from the list
    manualLine(7, "{state:'none',candidates:[]}");
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.empty());
    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));
    assertEquals(7, lineAt(0).getDouble("unitPrice"), 0);

    // list price 0
    manualLine(7, "{state:'none',candidates:[]}");
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(BigDecimal.ZERO));
    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));
    assertEquals(7, lineAt(0).getDouble("unitPrice"), 0);

    // tax-included list
    manualLine(7, "{state:'none',candidates:[]}");
    priceListOf("V1", "PL1", true);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("12.5")));
    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));
    assertEquals(7, lineAt(0).getDouble("unitPrice"), 0);
  }

  @Test
  void aManualLineKeepsItsPriceWhenTheConversionHasNoUsableRateOrTheOrganizationCurrencyIsUnknown()
      throws Exception {
    manualLine(7, "{state:'none',candidates:[]}");
    pending.getJSONObject("header").put("currencyId", "USD");
    when(lookups.currencyById("USD")).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("USD", "USD", "$", 2)));
    rowOwnedByRowOrgAndClient();
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("10")));
    when(lookups.organizationCurrencyId("ROW-ORG")).thenReturn(Optional.of("EUR"));
    when(lookups.conversionRate(any(), any(), eq("USD"), any())).thenReturn(Optional.empty());
    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));
    assertEquals(7, lineAt(0).getDouble("unitPrice"), 0);

    // unknown organization currency: nothing to read the list price in
    manualLine(7, "{state:'none',candidates:[]}");
    pending.getJSONObject("header").put("currencyId", "USD");
    when(lookups.organizationCurrencyId("ROW-ORG")).thenReturn(Optional.empty());
    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));
    assertEquals(7, lineAt(0).getDouble("unitPrice"), 0);
  }

  @Test
  void anOcrLineWithoutTheMarkerIsNeverPricedAndNeitherIsALegacyLine() throws Exception {
    JSONObject withoutMarker = doc();
    withoutMarker.getJSONObject("header").put("currencyId", "EUR");
    withoutMarker.getJSONArray("lines").getJSONObject(0).put("unitPrice", 7)
        .put("product", op("{state:'ambiguous',candidates:[{id:'P2',name:'Prod2'}]}"));
    use(withoutMarker);
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("12.5")));

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(7, lineAt(0).getDouble("unitPrice"), 0);
    assertFalse(lineAt(0).has("manual"));
    verify(lookups, never()).documentPriceList(any());
    verify(lookups, never()).productStandardPrice(anyString(), anyString());
  }

  @Test
  void repickingTheSameProductOfAManualLineIsANoOpThatDoesNotPriceIt() throws Exception {
    manualLine(0, "{state:'linked',id:'P2',name:'Prod2',matchedBy:'manual',candidates:[]}");
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("12.5")));
    String before = commit();

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    assertNothingWritten(before);
    verify(lookups, never()).productStandardPrice(anyString(), anyString());
  }

  @Test
  void aVendorChangedAndAProductPickedInTheSameRequestAreWorkedOutWithTheNewVendor()
      throws Exception {
    manualLine(0, "{state:'none',candidates:[]}");
    // the new vendor's list may be in any currency: the document keeps EUR, the lists price in
    // the organization currency
    pending.getJSONObject("header").put("currencySource", "default");
    priceListOf("V2", "PL2", false);
    priceListOf("V1", "PL1", false);
    organizationCurrencyIs("EUR");
    when(lookups.productStandardPrice("PL2", "P2")).thenReturn(Optional.of(new BigDecimal("3")));
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("99")));

    assertSaved(apply("{op:'selectVendor',id:'V2'}", "{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(3, lineAt(0).getDouble("unitPrice"), 0);
    assertEquals("EUR", header().getString("currencyId"));
    verify(lookups).documentPriceList("V2");
    verify(lookups, never()).productStandardPrice(eq("PL1"), anyString());
    verify(lookups, never()).documentCurrency(any(), any());
  }

  @Test
  void aManualLinePricedWithNoStoredCurrencyAsksTheDefaultWithTheRowOrganizationAndNoVendor()
      throws Exception {
    manualLine(0, "{state:'none',candidates:[]}");
    pending.getJSONObject("header").remove("currencyId");
    rowOwnedByRowOrgAndClient();
    when(lookups.documentCurrency(any(), any())).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("EUR", "EUR", "E", 2)));
    priceListOf("V2", "PL2", false);
    organizationCurrencyIs("EUR");
    when(lookups.productStandardPrice("PL2", "P2")).thenReturn(Optional.of(new BigDecimal("3")));

    assertSaved(apply("{op:'selectVendor',id:'V2'}", "{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(3, lineAt(0).getDouble("unitPrice"), 0);
    verify(lookups, atLeastOnce()).documentCurrency(isNull(), eq("ROW-ORG"));
    verify(lookups, never()).documentCurrency(notNull(), any());
  }

  @Test
  void aListInTheOrganizationCurrencyIsConvertedToTheDocumentCurrencyWithThePricePrecision()
      throws Exception {
    manualLine(0, "{state:'none',candidates:[]}");
    pending.getJSONObject("header").put("currencyId", "USD");
    when(lookups.currencyById("USD")).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("USD", "USD", "$", 2)));
    rowOwnedByRowOrgAndClient();
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("10")));
    when(lookups.organizationCurrencyId("ROW-ORG")).thenReturn(Optional.of("EUR"));
    when(lookups.priceScale("USD")).thenReturn(Optional.of(3));
    when(lookups.conversionRate(eq("ROW-ORG"), eq("ROW-CLIENT"), eq("USD"),
        eq(java.time.LocalDate.parse("2026-11-02")))).thenReturn(Optional.of(new BigDecimal("1.0833")));

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(10.833, lineAt(0).getDouble("unitPrice"), 0);
  }

  @Test
  void aListInAnotherCurrencyIsStillTakenAsIsWhenTheDocumentIsInTheOrganizationCurrency()
      throws Exception {
    manualLine(0, "{state:'none',candidates:[]}");
    organizationCurrencyIs("EUR");
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("12.5")));

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(12.5, lineAt(0).getDouble("unitPrice"), 0);
    verify(lookups, never()).conversionRate(any(), any(), any(), any());
  }

  @Test
  void aListInTheDocumentCurrencyIsStillMultipliedByTheRateWhenTheOrganizationHasAnother()
      throws Exception {
    manualLine(0, "{state:'none',candidates:[]}");
    pending.getJSONObject("header").put("currencyId", "USD");
    when(lookups.currencyById("USD")).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("USD", "USD", "$", 2)));
    rowOwnedByRowOrgAndClient();
    priceListOf("V1", "PL1", false);
    when(lookups.productStandardPrice("PL1", "P2")).thenReturn(Optional.of(new BigDecimal("90")));
    when(lookups.organizationCurrencyId("ROW-ORG")).thenReturn(Optional.of("EUR"));
    when(lookups.priceScale("USD")).thenReturn(Optional.of(2));
    when(lookups.conversionRate(eq("ROW-ORG"), eq("ROW-CLIENT"), eq("USD"),
        eq(java.time.LocalDate.parse("2026-11-02")))).thenReturn(Optional.of(new BigDecimal("1.47")));

    assertSaved(apply("{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(132.30, lineAt(0).getDouble("unitPrice"), 0);
  }

  private void rowOwnedByRowOrgAndClient() {
    org.openbravo.model.common.enterprise.Organization organization =
        mock(org.openbravo.model.common.enterprise.Organization.class);
    when(organization.getId()).thenReturn("ROW-ORG");
    org.openbravo.model.ad.system.Client client = mock(org.openbravo.model.ad.system.Client.class);
    when(client.getId()).thenReturn("ROW-CLIENT");
    when(row.getOrganization()).thenReturn(organization);
    when(row.getClient()).thenReturn(client);
  }

  @Test
  void addLineMarksTheLineAsManualAndOnlyAddLineDoes() throws Exception {
    assertSaved(apply("{op:'addLine'}"));

    assertTrue(lineAt(2).getBoolean("manual"));
    assertFalse(lineAt(0).has("manual"));
    assertFalse(lineAt(1).has("manual"));
  }

  @Test
  void aClientSuppliedManualKeyIsRefusedOnEveryOperation() throws Exception {
    String before = commit();
    String[] bad = {
        "{op:'addLine',manual:true}",
        "{op:'setLine',index:0,manual:true}",
        "{op:'setLine',index:0,manual:false,quantity:1}",
        "{op:'selectProduct',index:0,id:'P2',manual:true}",
        "{op:'newProduct',index:0,manual:true}",
        "{op:'removeLine',index:0,manual:true}",
        "{op:'setHeader',documentNo:'F-9',manual:true}",
        "{op:'selectVendor',id:'V2',manual:true}",
        "{op:'newVendor',manual:true}",
        "{op:'setCurrency',currencyId:'EUR',manual:true}" };
    for (String operation : bad) {
      assertRefusal(apply(operation), 400, "invalid_request");
    }
    assertNothingWritten(before);
  }

  // ------------------------------------------------------------------ newProduct

  @Test
  void newProductDefaultsTheNameToTheDescriptionAndDoesNotMarkWhenNothingDiffers()
      throws Exception {
    useProduct(0, "{state:'none',candidates:[]}");

    assertSaved(apply("{op:'newProduct',index:0}"));

    JSONObject product = lineAt(0).getJSONObject("product");
    assertEquals("new", product.getString("state"));
    assertTrue(product.isNull("id"));
    assertEquals("Tornillo", product.getJSONObject("new").getString("name"));
    // the alta follows the extraction: no default found, nothing the user changed
    assertFalse(state.adjusted);
  }

  /** The tenant has a default category C1 and a default unit U1 (what the worker pre-fills). */
  private void tenantDefaults() {
    when(lookups.defaultProductCategory(any())).thenReturn(Optional.of(new Party("C1", "Cat")));
    when(lookups.defaultUom()).thenReturn(Optional.of(new Party("U1", "Unit")));
  }

  @Test
  void newProductFromNonePreFillsTheDefaultsWithTheirSourceAndDoesNotMark() throws Exception {
    tenantDefaults();
    useProduct(0, "{state:'none',candidates:[]}");

    assertSaved(apply("{op:'newProduct',index:0}"));

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertEquals("C1", draft.getString("categoryId"));
    assertEquals("default", draft.getString("categorySource"));
    assertEquals("U1", draft.getString("uomId"));
    assertEquals("default", draft.getString("uomSource"));
    assertFalse(state.adjusted);
  }

  @Test
  void newProductPreFillsTheUnitTheLinePrintedWithTheOcrSource() throws Exception {
    tenantDefaults();
    when(lookups.uomByPrintedUnit("kg")).thenReturn(Optional.of(new Party("U2", "Kilogramo")));
    use(doc()).getJSONArray("lines").getJSONObject(0).put("unitPrinted", "kg")
        .put("product", op("{state:'ambiguous',id:null,candidates:[{id:'P2',name:'Prod2'}]}"));

    assertSaved(apply("{op:'newProduct',index:0}"));

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertEquals("U2", draft.getString("uomId"));
    assertEquals("ocr", draft.getString("uomSource"));
    assertEquals("default", draft.getString("categorySource"));
    assertFalse(state.adjusted, "ambiguous -> new unchanged does not mark");
  }

  @Test
  void newProductWithNoDefaultsLeavesTheCategoryAndTheUnitAbsent() throws Exception {
    useProduct(0, "{state:'none',candidates:[]}");

    apply("{op:'newProduct',index:0}");

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertFalse(draft.has("categoryId"));
    assertFalse(draft.has("categorySource"));
    assertFalse(draft.has("uomId"));
    assertFalse(draft.has("uomSource"));
  }

  @Test
  void newProductPreFillsWithTheRowsOrganizationNotTheSessions() throws Exception {
    org.openbravo.model.common.enterprise.Organization rowOrganization =
        mock(org.openbravo.model.common.enterprise.Organization.class);
    when(rowOrganization.getId()).thenReturn("ROW-ORG");
    when(row.getOrganization()).thenReturn(rowOrganization);
    useProduct(0, "{state:'none',candidates:[]}");

    apply("{op:'newProduct',index:0}");

    verify(lookups).defaultProductCategory("ROW-ORG");
  }

  @Test
  void aLiveGapOfTheVerdictIsStoredWithTheDocument() throws Exception {
    use(doc()).getJSONObject("header").put("vendor", op("{state:'new',extracted:{name:'Acme',"
        + "taxId:'B1'},candidates:[]}"));

    // Pinned to the flat layout: the live verdict reads the real flag, which a local environment
    // may have on (then the countries are read from the database).
    try (MockedStatic<com.etendoerp.go.common.GoAccountResolver> accounts =
        mockStatic(com.etendoerp.go.common.GoAccountResolver.class);
        MockedStatic<com.etendoerp.go.featureflags.GoFeatureFlags> flags = structuredFlag(false, accounts)) {
      apply("{op:'setHeader',documentNo:'F-9'}");
    }

    JSONObject validation = saved().getJSONObject("validation");
    assertFalse(validation.getBoolean("valid"));
    assertTrue(validation.getJSONArray("missing").toString().contains("vendorAddress"),
        validation.toString());
  }

  @Test
  void newProductPicksAnotherIdMarksAndTagsItManual() throws Exception {
    tenantDefaults();
    when(lookups.productCategoryById("C2")).thenReturn(Optional.of(new Party("C2", "Other")));
    useProduct(0, "{state:'none',candidates:[]}");

    apply("{op:'newProduct',index:0,categoryId:'C2'}");

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertEquals("C2", draft.getString("categoryId"));
    assertEquals("manual", draft.getString("categorySource"));
    assertEquals("default", draft.getString("uomSource"), "the untouched pick keeps its source");
    assertTrue(state.adjusted);
  }

  @Test
  void newProductResendingTheStoredIdsIsANoOpThatKeepsTheSources() throws Exception {
    useProduct(0, "{state:'new',id:null,candidates:[],new:{name:'Tornillo',categoryId:'C1',"
        + "categorySource:'default',uomId:'U1',uomSource:'ocr'}}");
    String before = commit();

    apply("{op:'newProduct',index:0,name:'Tornillo',categoryId:'C1',uomId:'U1'}");

    assertNothingWritten(before);
  }

  @Test
  void newProductResendingThePreFilledIdsKeepsTheirSourceAndDoesNotMark() throws Exception {
    tenantDefaults();
    useProduct(0, "{state:'none',candidates:[]}");

    apply("{op:'newProduct',index:0,categoryId:'C1',uomId:'U1'}");

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertEquals("default", draft.getString("categorySource"));
    assertEquals("default", draft.getString("uomSource"));
    assertFalse(state.adjusted);
  }

  @Test
  void newProductNullClearsTheIdAndItsSourceAndMarks() throws Exception {
    useProduct(0, "{state:'new',id:null,candidates:[],new:{name:'Tornillo',categoryId:'C1',"
        + "categorySource:'default',uomId:'U1',uomSource:'default'}}");

    apply("{op:'newProduct',index:0,uomId:null}");

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertFalse(draft.has("uomId"));
    assertFalse(draft.has("uomSource"));
    assertEquals("default", draft.getString("categorySource"));
    assertTrue(state.adjusted);
  }

  // Owner decision 2026-11-17: filling a value the OCR could not define does not mark.
  @Test
  void aLegacyNewBlockWithoutSourcesDoesNotMarkWhenTheUserFillsTheEmptyValue() throws Exception {
    useProduct(0, "{state:'new',id:null,candidates:[],new:{name:'Tornillo'}}");

    apply("{op:'newProduct',index:0,categoryId:'C1'}");

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertEquals("manual", draft.getString("categorySource"));
    assertFalse(state.adjusted);
  }

  @Test
  void aTenantWithoutDefaultCategoryDoesNotMarkWhenTheUserPicksOne() throws Exception {
    when(lookups.defaultProductCategory(any())).thenReturn(Optional.empty());
    when(lookups.productCategoryById("C1")).thenReturn(Optional.of(new Party("C1", "Cat")));
    useProduct(0, "{state:'none',candidates:[]}");

    apply("{op:'newProduct',index:0,categoryId:'C1'}");

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertEquals("C1", draft.getString("categoryId"));
    assertEquals("manual", draft.getString("categorySource"));
    assertFalse(state.adjusted);
  }

  @Test
  void anUnmatchedUnitWithNoDefaultDoesNotMarkWhenTheUserPicksOne() throws Exception {
    useProduct(0, "{state:'new',id:null,candidates:[],new:{name:'Tornillo',categoryId:'C1',"
        + "categorySource:'default'}}");

    apply("{op:'newProduct',index:0,uomId:'U1'}");

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertEquals("U1", draft.getString("uomId"));
    assertEquals("manual", draft.getString("uomSource"));
    assertEquals("default", draft.getString("categorySource"));
    assertFalse(state.adjusted);
  }

  @Test
  void fillingTheEmptyOneAndChangingTheOneThatHadAValueMarks() throws Exception {
    when(lookups.productCategoryById("C2")).thenReturn(Optional.of(new Party("C2", "Other")));
    useProduct(0, "{state:'new',id:null,candidates:[],new:{name:'Tornillo',categoryId:'C1',"
        + "categorySource:'default'}}");

    apply("{op:'newProduct',index:0,categoryId:'C2',uomId:'U1'}");

    assertTrue(state.adjusted);
  }

  @Test
  void fillingAnEmptyValueDoesNotRemoveAnEarlierMark() throws Exception {
    useProduct(0, "{state:'new',id:null,candidates:[],new:{name:'Tornillo'}}");

    apply("{op:'newProduct',index:0,name:'Tornillo B'}");
    assertTrue(state.adjusted);
    apply("{op:'newProduct',index:0,categoryId:'C1'}");

    assertTrue(state.adjusted, "sticky");
  }

  @Test
  void newProductRenamingMarksAndRevertingStillKeepsTheFlag() throws Exception {
    useProduct(0, "{state:'none',candidates:[]}");

    apply("{op:'newProduct',index:0,name:'Tornillo B'}");
    assertTrue(state.adjusted);
    apply("{op:'newProduct',index:0,name:'Tornillo'}");

    assertTrue(state.adjusted, "sticky");
  }

  @Test
  void theRequestCannotForgeASourceOrAStoredDisplayName() throws Exception {
    useProduct(0, "{state:'none',candidates:[]}");
    String before = commit();

    assertRefusal(apply("{op:'newProduct',index:0,uomSource:'ocr'}"), 400, "invalid_request");
    assertRefusal(apply("{op:'newProduct',index:0,categorySource:'default'}"), 400,
        "invalid_request");
    assertRefusal(apply("{op:'newProduct',index:0,category:'Cat'}"), 400, "invalid_request");
    assertNothingWritten(before);
  }

  @Test
  void newProductResolvesTheCategoryAndTheUnitServerSide() throws Exception {
    useProduct(0, "{state:'none',candidates:[]}");

    apply("{op:'newProduct',index:0,name:' Tornillo M8 ',categoryId:'C1',uomId:'U1'}");

    JSONObject draft = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertEquals("Tornillo M8", draft.getString("name"));
    assertEquals("C1", draft.getString("categoryId"));
    assertFalse(draft.has("category"), "only the id is stored: the name is added at read time");
    assertEquals("U1", draft.getString("uomId"));
    assertFalse(draft.has("uom"));
    assertTrue(saved().getJSONObject("validation").getJSONArray("missing").toString()
        .indexOf("line[0].product") < 0);
  }

  @Test
  void anUnknownCategoryOrUnitIsRefusedWithTheLineIndex() throws Exception {
    useProduct(0, "{state:'none',candidates:[]}");
    String before = commit();

    NeoResponse category = apply("{op:'newProduct',index:0,categoryId:'NOPE'}");
    NeoResponse unit = apply("{op:'newProduct',index:0,uomId:'NOPE'}");

    assertRefusal(category, 422, "unknown_category");
    assertRefusal(unit, 422, "unknown_uom");
    assertEquals(0, unit.getBody().getJSONObject("error").getInt("index"));
    assertNothingWritten(before);
  }

  @Test
  void aNullCategoryClearsItAndAnAbsentOneKeepsTheStoredOne() throws Exception {
    useProduct(0, "{state:'new',id:null,candidates:[],new:{name:'Tornillo',categoryId:'C1',"
        + "category:'Cat',uomId:'U1',uom:'Unit'}}");

    apply("{op:'newProduct',index:0,name:'Tornillo B'}");
    JSONObject kept = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertEquals("C1", kept.getString("categoryId"));
    assertEquals("U1", kept.getString("uomId"));

    apply("{op:'newProduct',index:0,categoryId:null}");
    JSONObject cleared = lineAt(0).getJSONObject("product").getJSONObject("new");
    assertFalse(cleared.has("categoryId"));
    assertFalse(cleared.has("category"));
    assertEquals("U1", cleared.getString("uomId"));
    assertEquals("Tornillo B", cleared.getString("name"));
  }

  @Test
  void repeatingTheSameAltaIsANoOp() throws Exception {
    useProduct(0, "{state:'new',id:null,candidates:[],new:{name:'Tornillo',categoryId:'C1',"
        + "category:'Cat',uomId:'U1',uom:'Unit'}}");
    String before = commit();

    apply("{op:'newProduct',index:0}");
    apply("{op:'newProduct',index:0,name:'Tornillo',categoryId:'C1',uomId:'U1'}");

    assertNothingWritten(before);
  }

  @Test
  void anAltaOverALinkedProductBecomesNewAndKeepsItsCandidates() throws Exception {
    assertSaved(apply("{op:'newProduct',index:0}"));

    JSONObject product = lineAt(0).getJSONObject("product");
    assertEquals("new", product.getString("state"));
    assertTrue(product.isNull("id"));
    assertEquals("P2", product.getJSONArray("candidates").getJSONObject(0).getString("id"));
    assertTrue(state.adjusted);
  }

  @Test
  void aProductNameThatIsNotAStringIsInvalidValue() throws Exception {
    assertRefusal(apply("{op:'newProduct',index:0,name:7}"), 422, "invalid_value");
  }

  @Test
  void aBlankNameFallsBackToTheDescriptionForValidation() throws Exception {
    useProduct(0, "{state:'none',candidates:[]}");

    apply("{op:'newProduct',index:0,name:'  ',categoryId:'C1',uomId:'U1'}");

    assertEquals("", lineAt(0).getJSONObject("product").getJSONObject("new").getString("name"));
    // an empty name falls back to the line description: the line is complete
    assertEquals(-1, saved().getJSONObject("validation").getJSONArray("missing").toString()
        .indexOf("line[0].product"));
  }

  // ------------------------------------------------------------------ ADJUSTED

  @Test
  void aRevertedEditStillMarksBecauseEachOperationComparesWithThePreviousOne() throws Exception {
    assertSaved(apply("{op:'setLine',index:0,quantity:12}", "{op:'setLine',index:0,quantity:10}"));

    assertEquals(10, lineAt(0).getDouble("quantity"), 0);
    assertTrue(state.adjusted);
  }

  @Test
  void theFlagIsStickyAcrossRequests() throws Exception {
    apply("{op:'setLine',index:0,quantity:12}");
    apply("{op:'setLine',index:0,quantity:10}");

    assertTrue(state.adjusted);
    verify(row, never()).setAdjusted(false);
  }

  @Test
  void aServerDerivedChangeAloneNeverMarks() throws Exception {
    useVendor("{state:'ambiguous',candidates:[],extracted:{name:'ACME SL',taxId:'B1'}}");

    apply("{op:'newVendor'}");

    // the taxes became pending_vendor and the total/validation were recomputed: no mark
    assertFalse(state.adjusted);
  }

  @Test
  void theEditsOfTheMatrixMarkEachOnItsOwn() throws Exception {
    String[] marking = {
        "{op:'setHeader',documentNo:'X'}",
        "{op:'setHeader',invoiceDate:'2026-01-01'}",
        "{op:'setLine',index:0,description:'Otra'}",
        "{op:'setLine',index:0,quantity:11}",
        "{op:'setLine',index:0,unitPrice:11}",
        "{op:'setLine',index:0,taxRate:10}",
        "{op:'setLine',index:0,discount:5}",
        "{op:'addLine'}",
        "{op:'removeLine',index:0}",
        "{op:'selectVendor',id:'V2'}",
        "{op:'newVendor'}" };
    for (String operation : marking) {
      state = new RowState();
      state.currentData = DOC;
      apply(operation);
      assertTrue(state.adjusted, operation);
    }
  }

  // ------------------------------------------------------------------ status and skeleton

  @Test
  void anEditedReadyDocumentGoesBackToPendingReviewUnreviewed() throws Exception {
    state.status = "READY";
    state.reviewed = true;

    assertSaved(apply("{op:'setLine',index:0,quantity:11}"));

    assertEquals("PENDING_REVIEW", state.status);
    assertFalse(state.reviewed);
    assertNull(state.errorCode);
  }

  @Test
  void aReadyDocumentWhoseEditMakesItInvalidBecomesAnError() throws Exception {
    state.status = "READY";
    state.reviewed = true;

    apply("{op:'setHeader',invoiceDate:null}");

    assertEquals("ERROR", state.status);
    assertEquals("MISSING_FIELDS", state.errorCode);
    assertFalse(state.reviewed);
  }

  @Test
  void aNoOpOnAReadyDocumentLeavesItReadyAndReviewed() throws Exception {
    state.status = "READY";
    state.reviewed = true;

    apply("{op:'setHeader',documentNo:'FC-1'}");

    assertEquals("READY", state.status);
    assertTrue(state.reviewed);
    verify(dal, never()).save(any());
  }

  @Test
  void anErrorDocumentThatTheEditCompletesMovesToPendingReview() throws Exception {
    use(doc()).getJSONObject("header").put("invoiceDate", JSONObject.NULL);
    state.status = "ERROR";
    state.errorCode = "MISSING_FIELDS";

    apply("{op:'setHeader',invoiceDate:'2026-11-02'}");

    assertEquals("PENDING_REVIEW", state.status);
    assertNull(state.errorCode);
  }

  @Test
  void anUnreadableRowIsCompletedByHandFromTheSkeleton() throws Exception {
    state.currentData = null;
    state.status = "ERROR";
    state.errorCode = "UNREADABLE";

    assertSaved(apply("{op:'selectVendor',id:'V2'}", "{op:'setHeader',invoiceDate:'2026-11-02',"
        + "documentNo:'A-1',paymentMethodId:'PM1'}", "{op:'addLine'}", "{op:'setLine',index:0,description:'Tornillo',"
        + "quantity:2,unitPrice:5,taxRate:21}", "{op:'selectProduct',index:0,id:'P2'}"));

    assertEquals(1, saved().getInt("version"));
    assertEquals("PENDING_REVIEW", state.status);
    assertNull(state.errorCode);
    // 2 x 5 + 21 % = 12.10
    assertEquals(12.1, header().getDouble("totalAmount"), 0.0001);
    assertEquals("T21", lineAt(0).getJSONObject("tax").getString("id"));
    verify(row).setBusinessPartner(null);
  }

  @Test
  void theFirstEffectiveEditOfAnUnreadableRowPersistsTheSkeletonAsAnError() throws Exception {
    state.currentData = null;
    state.status = "ERROR";
    state.errorCode = "SERVICE_FAILURE";

    assertSaved(apply("{op:'setHeader',documentNo:'A-1'}"));

    assertNotNull(state.currentData);
    assertEquals("A-1", header().getString("documentNo"));
    assertEquals("ERROR", state.status);
    assertEquals("MISSING_FIELDS", state.errorCode);
    assertTrue(state.adjusted);
  }

  @Test
  void aNoOpOnASkeletonRowPersistsNothing() throws Exception {
    state.currentData = null;
    state.status = "ERROR";
    state.errorCode = "UNREADABLE";

    assertSaved(apply("{op:'setHeader',documentNo:''}"));

    assertNull(state.currentData);
    verify(dal, never()).save(any());
    assertEquals("UNREADABLE", state.errorCode);
  }

  @Test
  void aStoredDocumentThatIsNotJsonIsReplacedByTheSkeleton() throws Exception {
    state.currentData = "{not json";

    assertSaved(apply("{op:'setHeader',documentNo:'A-1'}"));

    assertEquals("A-1", header().getString("documentNo"));
  }

  @Test
  void extractedDataIsNeverTouched() throws Exception {
    apply("{op:'setLine',index:0,quantity:11}", "{op:'newVendor'}");

    verify(row, never()).setExtractedData(any());
  }

  @Test
  void aDocumentOverOneMegabyteAfterTheEditIsRefused() throws Exception {
    use(doc()).put("junk", "x".repeat(1_100_000));
    String before = commit();

    assertRefusal(apply("{op:'setLine',index:0,quantity:11}"), 413, "document_too_large");

    assertEquals(before, state.currentData);
    verify(dal, never()).save(any());
    assertFalse(state.adjusted);
  }

  @Test
  void theSavedRowIsFlushedAndRefreshedBeforeAnswering() throws Exception {
    apply("{op:'setLine',index:0,quantity:11}");

    verify(dal).save(row);
    verify(dal).flush();
    verify(dal).refresh(row);
  }

  // ------------------------------------------------------------------ setCurrency (ETP-6051)

  /** A document that stores EUR with the given source, optionally flagging a printed CHF. */
  private void storedEur(String source, boolean chfUnavailable) throws Exception {
    JSONObject document = use(doc());
    JSONObject header = document.getJSONObject("header").put("currencyId", "EUR");
    if (source != null) {
      header.put("currencySource", source);
    }
    if (chfUnavailable) {
      header.put("currencyUnavailable", "CHF");
      document.put("notices", new JSONArray().put("currency_symbol_ambiguous"));
    }
  }

  private NeoResponse setEurWithOrgCurrencyEur() throws Exception {
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("ORG1");
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("CL1");
    when(row.getOrganization()).thenReturn(org);
    when(row.getClient()).thenReturn(client);
    stubCurrency("EUR", true, "0");
    return setCurrencyWithOrgCurrencyEur("EUR");
  }

  private void stubCurrency(String id, boolean active, String ownerClient) {
    Currency currency = mock(Currency.class);
    when(currency.isActive()).thenReturn(active);
    Client owner = mock(Client.class);
    when(owner.getId()).thenReturn(ownerClient);
    when(currency.getClient()).thenReturn(owner);
    when(dal.get(Currency.class, id)).thenReturn(currency);
  }

  private NeoResponse setCurrencyWithOrgCurrencyEur(String id) throws Exception {
    try (MockedStatic<OBCurrencyUtils> utils = mockStatic(OBCurrencyUtils.class);
        MockedStatic<CurrencyOptionsHandler> options = mockStatic(CurrencyOptionsHandler.class)) {
      utils.when(() -> OBCurrencyUtils.getOrgCurrency("ORG1")).thenReturn("EUR");
      options.when(() -> CurrencyOptionsHandler.selectableCurrencies(any(), any(), any(), any()))
          .thenReturn(java.util.Map.of());
      return apply("{op:'setCurrency',currencyId:'" + id + "'}");
    }
  }

  private void rowOfOrg1() {
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("ORG1");
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("CL1");
    when(row.getOrganization()).thenReturn(org);
    when(row.getClient()).thenReturn(client);
  }

  @Test
  void theStoredCurrencyWithNoConversionRangeIsAcceptedAndClearsTheUnavailableFlag()
      throws Exception {
    JSONObject document = use(doc());
    document.getJSONObject("header").put("currencyId", "CHF").put("currencySource", "default")
        .put("currencyUnavailable", "XXX");
    rowOfOrg1();
    stubCurrency("CHF", true, "CL1");

    assertSaved(setCurrencyWithOrgCurrencyEur("CHF"));

    assertWritten();
    assertEquals("CHF", header().getString("currencyId"));
    assertEquals("manual", header().getString("currencySource"));
    assertFalse(header().has("currencyUnavailable"));
    assertFalse(state.adjusted);
  }

  @Test
  void aDifferentNonSelectableCurrencyIsStillInvalid() throws Exception {
    storedEur("default", false);
    rowOfOrg1();
    stubCurrency("CHF", true, "CL1");
    String before = commit();

    assertRefusal(setCurrencyWithOrgCurrencyEur("CHF"), 422, "invalid_currency");

    assertNothingWritten(before);
  }

  @Test
  void theStoredCurrencyThatIsInactiveUnknownOrOfAnotherTenantIsInvalid() throws Exception {
    JSONObject document = use(doc());
    document.getJSONObject("header").put("currencyId", "CHF").put("currencySource", "default");
    rowOfOrg1();
    stubCurrency("CHF", false, "CL1");
    assertRefusal(setCurrencyWithOrgCurrencyEur("CHF"), 422, "invalid_currency");

    stubCurrency("CHF", true, "OTHER");
    assertRefusal(setCurrencyWithOrgCurrencyEur("CHF"), 422, "invalid_currency");

    when(dal.get(Currency.class, "CHF")).thenReturn(null);
    assertRefusal(setCurrencyWithOrgCurrencyEur("CHF"), 422, "invalid_currency");
  }

  @Test
  void theSameCurrencyStillUnavailablePersistsAsManualAndIsNotAdjusted() throws Exception {
    storedEur("default", true);

    assertSaved(setEurWithOrgCurrencyEur());

    assertWritten();
    assertEquals("EUR", header().getString("currencyId"));
    assertEquals("manual", header().getString("currencySource"));
    assertFalse(header().has("currencyUnavailable"));
    assertEquals(0, saved().getJSONArray("notices").length());
    assertFalse(state.adjusted);
  }

  @Test
  void theSameCurrencyWithADefaultSourcePersistsAsManualAndIsNotAdjusted() throws Exception {
    storedEur("default", false);

    assertSaved(setEurWithOrgCurrencyEur());

    assertWritten();
    assertEquals("manual", header().getString("currencySource"));
    assertFalse(state.adjusted);
  }

  @Test
  void aFullyIdenticalSetCurrencyIsANoOp() throws Exception {
    storedEur("manual", false);
    String before = commit();

    assertSaved(setEurWithOrgCurrencyExpectingNoWrite());

    assertNothingWritten(before);
  }

  private NeoResponse setEurWithOrgCurrencyExpectingNoWrite() throws Exception {
    return setEurWithOrgCurrencyEur();
  }

  @Test
  void aVendorChangeAfterAcceptingTheShownCurrencyKeepsIt() throws Exception {
    storedEur("default", true);
    assertSaved(setEurWithOrgCurrencyEur());
    when(lookups.documentCurrency(eq("V2"), any())).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("USD", "USD", "$", 2)));
    when(lookups.currencyById("EUR")).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("EUR", "EUR", "E", 2)));

    assertSaved(apply("{op:'selectVendor',id:'V2'}"));

    assertEquals("EUR", header().getString("currencyId"));
    assertEquals("manual", header().getString("currencySource"));
  }

  // ---- setCurrency: the choice, its refusals, its op shape and what it recomputes (ETP-6051)

  /**
   * Runs setCurrency {@code id} for a row whose organization currency is {@code orgCurrency}; the
   * {@code selectable} ids are what the invoice selector would offer, {@code active} the state of
   * the currency record ({@code null} record when {@code exists} is false).
   */
  private NeoResponse setCurrency(String id, String orgCurrency, java.util.Set<String> selectable,
      boolean exists, boolean active) throws Exception {
    Organization org = mock(Organization.class);
    when(org.getId()).thenReturn("ORG1");
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("CL1");
    when(row.getOrganization()).thenReturn(org);
    when(row.getClient()).thenReturn(client);
    Currency currencyRecord = null;
    if (exists) {
      currencyRecord = mock(Currency.class);
      when(currencyRecord.isActive()).thenReturn(active);
      Client owner = mock(Client.class);
      when(owner.getId()).thenReturn("0");
      when(currencyRecord.getClient()).thenReturn(owner);
    }
    when(dal.get(Currency.class, id)).thenReturn(currencyRecord);
    java.util.Map<String, String> offered = new java.util.LinkedHashMap<>();
    selectable.forEach(key -> offered.put(key, key));
    try (MockedStatic<OBCurrencyUtils> utils = mockStatic(OBCurrencyUtils.class);
        MockedStatic<CurrencyOptionsHandler> options = mockStatic(CurrencyOptionsHandler.class)) {
      utils.when(() -> OBCurrencyUtils.getOrgCurrency("ORG1")).thenReturn(orgCurrency);
      options.when(() -> CurrencyOptionsHandler.selectableCurrencies(any(), anyString(), anyString(),
          anyString())).thenReturn(offered);
      return apply("{op:'setCurrency',currencyId:'" + id + "'}");
    }
  }

  @Test
  void aSelectableCurrencyIsChosenAsManualAdjustsTheDocumentAndRecomputesTheTotal()
      throws Exception {
    when(lookups.currencyById("JPY")).thenReturn(Optional.of(
        new OcrLookups.DocCurrency("JPY", "JPY", "Y", 0)));
    JSONObject document = use(doc());
    document.getJSONObject("header").put("currencyId", "EUR").put("currencySource", "printed")
        .put("currencyUnavailable", "CHF");
    document.put("notices", new JSONArray().put("something_else").put("currency_symbol_ambiguous")
        .put("another"));

    assertSaved(setCurrency("JPY", "EUR", java.util.Set.of("JPY"), true, true));

    assertEquals("JPY", header().getString("currencyId"));
    assertEquals("manual", header().getString("currencySource"));
    assertFalse(header().has("currencyUnavailable"));
    JSONArray notices = saved().getJSONArray("notices");
    assertEquals(2, notices.length());
    assertEquals("something_else", notices.getString(0));
    assertEquals("another", notices.getString(1));
    assertTrue(state.adjusted);
    // net 140, tax round0(29.4) = 29 at scale 0 (it was 169.4 at two decimals)
    assertEquals(169, header().getDouble("totalAmount"), 0);
    assertEquals(10, lineAt(0).getDouble("unitPrice"), 0);
    assertEquals(20, lineAt(1).getDouble("unitPrice"), 0);
  }

  @Test
  void theOrganizationCurrencyIsAlwaysSelectable() throws Exception {
    use(doc()).getJSONObject("header").put("currencyId", "USD");

    assertSaved(setCurrency("EUR", "EUR", java.util.Set.of(), true, true));

    assertEquals("EUR", header().getString("currencyId"));
    assertEquals("manual", header().getString("currencySource"));
    assertTrue(state.adjusted);
  }

  @Test
  void anInactiveAnUnknownAndANonSelectableCurrencyAreRefusedAndNothingIsWritten()
      throws Exception {
    use(doc()).getJSONObject("header").put("currencyId", "EUR");
    String before = commit();

    assertRefusal(setCurrency("OLD", "EUR", java.util.Set.of("OLD"), true, false), 422,
        "invalid_currency");
    assertRefusal(setCurrency("GONE", "EUR", java.util.Set.of("GONE"), false, false), 422,
        "invalid_currency");
    assertRefusal(setCurrency("CHF", "EUR", java.util.Set.of("USD"), true, true), 422,
        "invalid_currency");
    assertNothingWritten(before);
  }

  @Test
  void aRowWithoutAnOrganizationCurrencyRefusesAnyCurrency() throws Exception {
    String before = commit();

    assertRefusal(setCurrency("USD", null, java.util.Set.of("USD"), true, true), 422,
        "invalid_currency");
    assertNothingWritten(before);
  }

  @Test
  void aSetCurrencyOpWithExtraKeysOrAMissingOrNonIdCurrencyIsInvalid() throws Exception {
    String before = commit();
    String[] bad = { "{op:'setCurrency'}", "{op:'setCurrency',currencyId:'EUR',rate:1.2}",
        "{op:'setCurrency',currencyId:5}", "{op:'setCurrency',currencyId:''}",
        "{op:'setCurrency',currencyId:'   '}", "{op:'setCurrency',currencyId:{}}",
        "{op:'setCurrency',currencyId:true}", "{op:'setCurrency',id:'EUR'}" };
    for (String operation : bad) {
      assertRefusal(apply(operation), 400, "invalid_request");
    }
    assertNothingWritten(before);
  }

  // ------------------------------------------------------------------ payment terms (ETP-6360)

  private static final String PRINTED_DUE = "2026-11-03";

  private JSONObject headerOfDoc() throws Exception {
    return use(doc()).getJSONObject("header");
  }

  private static TermRow term(String id, String name, long days, boolean active,
      boolean installments, boolean nextBusinessDay) {
    return new TermRow(id, name, days, active, installments, nextBusinessDay);
  }

  @Test
  void aVendorChangeOnADocumentWithoutPrintedPaymentDataTakesTheNewVendorsTerm() throws Exception {
    vendorTermId = "PT9";
    termsById.put("PT9", term("PT9", "Net 9", 9, true, false, false));

    apply("{op:'selectVendor',id:'V2'}");

    assertEquals("PT9", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-11", header().getString("dueDate"));
  }

  @Test
  void aVendorChangeOnADocumentWithPrintedPaymentDataKeepsTheTermAndTheDueDate() throws Exception {
    headerOfDoc().put("printedDueDate", PRINTED_DUE);
    vendorTermId = "PT9";
    termsById.put("PT9", term("PT9", "Net 9", 9, true, false, false));

    apply("{op:'selectVendor',id:'V2'}");

    assertEquals("PT1", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals(PRINTED_DUE, header().getString("dueDate"));
  }

  @Test
  void printedTermsOrAMixedScheduleAlsoCountAsPrintedPaymentData() throws Exception {
    headerOfDoc().put("printedPaymentTerms", "30 días");
    vendorTermId = "PT9";
    termsById.put("PT9", term("PT9", "Net 9", 9, true, false, false));
    apply("{op:'selectVendor',id:'V2'}");
    assertEquals("PT1", header().getJSONObject("paymentTerms").getString("id"));

    state = new RowState();
    headerOfDoc().put("mixedPaymentSchedule", true);
    apply("{op:'selectVendor',id:'V2'}");
    assertEquals("PT1", header().getJSONObject("paymentTerms").getString("id"));
  }

  @Test
  void aNewSupplierNeverGetsTheDefaultTermAndDoesNotMarkTheDocument() throws Exception {
    useVendor("{state:'none',candidates:[],extracted:{name:'ACME SL',taxId:'B1'}}");

    assertSaved(apply("{op:'newVendor'}"));

    assertTrue(header().isNull("paymentTerms"));
    assertTrue(header().isNull("proposedPaymentTerms"));
    assertTrue(header().isNull("dueDate"));
    assertFalse(state.adjusted, "recalculating the payment fields is not a user edit");
  }

  @Test
  void aVendorTermWithInstallmentsIsSkippedForTheDefaultAndTheHeaderSaysSo() throws Exception {
    vendorTermId = "PT9";
    termsById.put("PT9", term("PT9", "Split", 9, true, true, false));
    defaultTerm = term("PT30", "30 Días", 30, true, false, true);

    apply("{op:'selectVendor',id:'V2'}");

    assertEquals("PT30", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals("supplierTermInstallments", header().getString("paymentNotice"));

    apply("{op:'setHeader',paymentTermId:'PT1'}");

    assertTrue(header().isNull("paymentNotice"), "an explicit choice clears the notice");
  }

  @Test
  void choosingATermWithInstallmentsIsRefused() throws Exception {
    termsById.put("PTI", term("PTI", "Split", 9, true, true, false));
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',paymentTermId:'PTI'}");

    assertRefusal(response, 422, "payment_term_installments");
    assertNothingWritten(before);
  }

  @Test
  void choosingAnInactiveTermIsAnInvalidValue() throws Exception {
    termsById.put("PTX", term("PTX", "Old", 9, false, false, false));
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',paymentTermId:'PTX'}");

    assertRefusal(response, 422, "invalid_value");
    assertNothingWritten(before);
  }

  @Test
  void aDueDateReusesTheSimpleTermOfThoseDaysAndShowsTheNativeDate() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));

    // 2026-11-02 + 5 is Saturday: the term moves it to Monday, as native does
    apply("{op:'setHeader',dueDate:'2026-11-07'}");

    assertEquals("PT5", header().getJSONObject("paymentTerms").getString("id"));
    assertTrue(header().isNull("proposedPaymentTerms"));
    assertEquals("2026-11-09", header().getString("dueDate"));
    assertTrue(state.adjusted);
  }

  @Test
  void aDueDateWithNoSimpleTermProposesOneWithTheRegularNamingAndTheNativeDate() throws Exception {
    apply("{op:'setHeader',dueDate:'2026-11-07'}");

    assertTrue(header().isNull("paymentTerms"));
    JSONObject proposed = header().getJSONObject("proposedPaymentTerms");
    assertEquals("5 Días", proposed.getString("name"));
    assertEquals(5, proposed.getInt("days"));
    assertFalse(proposed.has("reactivate"), "a term that does not exist is created (D24)");
    assertFalse(header().toString().contains("calendar"), "no calendar-days duplicate terms");
    assertEquals("2026-11-09", header().getString("dueDate"));
  }

  @Test
  void anInactiveSimpleTermIsProposedSoItIsReactivatedNotDuplicated() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, false, false, true));

    apply("{op:'setHeader',dueDate:'2026-11-07'}");

    assertTrue(header().isNull("paymentTerms"));
    assertEquals("5 Días", header().getJSONObject("proposedPaymentTerms").getString("name"));
    assertEquals("2026-11-09", header().getString("dueDate"));
    assertTrue(header().getJSONObject("proposedPaymentTerms").getBoolean("reactivate"),
        "an inactive term will be reactivated, not created (D24)");
  }

  @Test
  void aSupplierWithFixedPayDaysRefusesADueDateTheTermCannotProduce() throws Exception {
    fixedPayDays = true;
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',dueDate:'2026-11-07'}");

    assertRefusal(response, 422, "due_date_unreachable");
    assertEquals("dueDate", response.getBody().getJSONObject("error").getString("field"));
    assertNothingWritten(before);
  }

  @Test
  void aSupplierWithFixedPayDaysAcceptsADueDateTheTermDoesProduce() throws Exception {
    fixedPayDays = true;

    // 2026-11-02 + 7 is Monday: nothing moves it
    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-09'}"));

    assertEquals("2026-11-09", header().getString("dueDate"));
  }

  @Test
  void aSupplierWithFixedPayDaysRefusesANewNumberOfDaysItCannotHonour() throws Exception {
    fixedPayDays = true;
    String before = commit();

    // 2026-11-02 + 5 is Saturday, native moves it to Monday: not what "5 days" means here
    assertRefusal(apply("{op:'setHeader',newPaymentTermDays:5}"), 422, "due_date_unreachable");
    assertNothingWritten(before);
  }

  @Test
  void onlyExplicitPaymentOperationsMarkTheDocumentAndNothingIsLogged() throws Exception {
    headerOfDoc().put("originalPayment", op("{dueDate:'2026-11-03'}"));
    use(pending).put("paymentHistory", new JSONArray().put(op("{legacy:true}")));

    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-10'}"));

    assertTrue(state.adjusted);
    assertFalse(saved().has("paymentHistory"), "the legacy log is dropped");
    assertEquals("2026-11-03", header().getJSONObject("originalPayment").getString("dueDate"));
  }

  @Test
  void theOriginalProposalIsStoredOnceAndSurvivesTheEdits() throws Exception {
    headerOfDoc().remove("paymentTerms");
    pending.getJSONObject("header").remove("proposedPaymentTerms");
    pending.getJSONObject("header").remove("dueDate");

    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-10'}"));

    JSONObject original = header().getJSONObject("originalPayment");
    assertEquals("PT1", original.getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-03", original.getString("dueDate"));
    assertEquals("2026-11-10", header().getString("dueDate"));
  }

  @Test
  void theTermLookupsStayInsideTheClientAndTheOrganizationTree() throws Exception {
    List<String> executed = new java.util.ArrayList<>();
    List<Map<Integer, Object>> bindings = new java.util.ArrayList<>();
    Session session = dal.getSession();
    org.mockito.Mockito.doAnswer(inv -> {
      ReturningWork<?> work = inv.getArgument(0);
      return work.execute(recordingConnection(executed, bindings));
    }).when(session).doReturningWork(any());

    apply("{op:'setHeader',paymentTermId:'PT1'}");

    int lookupCount = 0;
    for (int i = 0; i < executed.size(); i++) {
      if (executed.get(i).contains("from c_paymentterm pt")) {
        lookupCount++;
        assertTrue(executed.get(i).contains("pt.ad_client_id = ?"));
        assertTrue(executed.get(i).contains("ad_isorgincluded(?, pt.ad_org_id, pt.ad_client_id) <> -1"));
        assertEquals("CLIENT-1", bindings.get(i).get(3));
        assertEquals(READABLE_ORG, bindings.get(i).get(4));
      }
    }
    assertTrue(lookupCount > 0);
  }

  /** A connection whose statements are the mocked database's, recording their SQL and bindings. */
  private Connection recordingConnection(List<String> executed, List<Map<Integer, Object>> bindings)
      throws Exception {
    Connection connection = mock(Connection.class);
    when(connection.prepareStatement(anyString())).thenAnswer(inv -> {
      String sql = inv.getArgument(0);
      PreparedStatement query = mock(PreparedStatement.class);
      Map<Integer, Object> bound = new HashMap<>();
      org.mockito.Mockito.doAnswer(b -> bound.put(b.getArgument(0), b.getArgument(1)))
          .when(query).setString(anyInt(), any());
      org.mockito.Mockito.doAnswer(b -> bound.put(b.getArgument(0), b.getArgument(1)))
          .when(query).setDate(anyInt(), any(Date.class));
      when(query.executeQuery()).thenAnswer(i -> {
        executed.add(sql);
        bindings.add(bound);
        return answer(sql, bound);
      });
      return query;
    });
    return connection;
  }

  /** A stored document whose payment fields were never initialized, over this extraction. */
  private void initializeFrom(String extractedJson) throws Exception {
    when(row.getExtractedData()).thenReturn(extractedJson);
    JSONObject header = headerOfDoc();
    header.remove("paymentTerms");
    header.remove("proposedPaymentTerms");
    header.remove("dueDate");
  }

  @Test
  void aPrintedSaturdayDueDateReusesTheExistingTermAndShowsTheNativeMonday() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    initializeFrom("{payment_deadlines:[{date:'2026-11-07'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals("2026-11-07", header().getString("printedDueDate"));
    assertEquals("PT5", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-09", header().getString("dueDate"));
  }

  @Test
  void aPrintedDueDateWithNoSimpleTermStartsAsAProposalOfTheDaysBetweenTheDates() throws Exception {
    initializeFrom("{payment_deadlines:[{date:'2026-11-12'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertTrue(header().isNull("paymentTerms"));
    assertEquals(10, header().getJSONObject("proposedPaymentTerms").getInt("days"));
    assertEquals("10 Días", header().getJSONObject("proposedPaymentTerms").getString("name"));
    assertEquals("2026-11-12", header().getString("dueDate"));
  }

  @Test
  void aNewSupplierWithoutPrintedPaymentDataStartsWithBothFieldsEmpty() throws Exception {
    initializeFrom("{}");
    use(pending).getJSONObject("header").put("vendor", op(
        "{state:'new',candidates:[],extracted:{name:'ACME SL',taxId:'B1'}}"));

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertTrue(header().isNull("paymentTerms"));
    assertTrue(header().isNull("proposedPaymentTerms"));
    assertTrue(header().isNull("dueDate"));
  }

  @Test
  void aLinkedSupplierWithoutPrintedPaymentDataStartsWithItsOwnTerm() throws Exception {
    vendorTermId = "PT9";
    termsById.put("PT9", term("PT9", "Net 9", 9, true, false, false));
    initializeFrom("{}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals("PT9", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-11", header().getString("dueDate"));
  }

  @Test
  void anInvoiceDateChangeReResolvesAProposalAgainstTheInactiveTermsOwnNextBusinessDay()
      throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, false, false, false));
    JSONObject head = headerOfDoc();
    head.put("paymentTerms", JSONObject.NULL).put("dueDate", "2026-11-07")
        .put("proposedPaymentTerms", op("{name:'5 Días',days:5,scopeKey:'C:O'}"));

    // 2026-11-09 + 5 is Saturday; the reactivated term keeps Saturday, it does not roll to Monday
    assertSaved(apply("{op:'setHeader',invoiceDate:'2026-11-09'}"));

    assertEquals("2026-11-14", header().getString("dueDate"));
    assertEquals(5, header().getJSONObject("proposedPaymentTerms").getInt("days"));
  }

  @Test
  void anInvoiceDateChangeReResolvesAProposalToTheExistingActiveTerm() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    JSONObject head = headerOfDoc();
    head.put("paymentTerms", JSONObject.NULL).put("dueDate", "2026-11-07")
        .put("proposedPaymentTerms", op("{name:'5 Días',days:5,scopeKey:'C:O'}"));

    assertSaved(apply("{op:'setHeader',invoiceDate:'2026-11-09'}"));

    assertEquals("PT5", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-16", header().getString("dueDate"), "Saturday moves to Monday");
  }

  @Test
  void aSimpleTermOfThoseDaysOutsideTheOrganizationTreeRefusesTheDueDateEdit() throws Exception {
    termOutsideTheTree = new String[] { "5 Días", "Org B" };
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',dueDate:'2026-11-07'}");

    assertRefusal(response, 422, "payment_term_out_of_org");
    JSONObject error = response.getBody().getJSONObject("error");
    assertEquals("dueDate", error.getString("field"));
    assertEquals("5 Días", error.getString("termName"));
    assertEquals("Org B", error.getString("orgName"));
    assertNothingWritten(before);
  }

  @Test
  void aSimpleTermOutsideTheOrganizationTreeAlsoRefusesANewNumberOfDays() throws Exception {
    termOutsideTheTree = new String[] { "5 Días", "Org B" };
    String before = commit();

    assertRefusal(apply("{op:'setHeader',newPaymentTermDays:5}"), 422, "payment_term_out_of_org");
    assertNothingWritten(before);
  }

  @Test
  void anInTreeTermIsStillReusedWhenAnotherOneExistsOutsideTheTree() throws Exception {
    termOutsideTheTree = new String[] { "5 Días", "Org B" };
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, false));

    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-07'}"));

    assertEquals("PT5", header().getJSONObject("paymentTerms").getString("id"));
  }

  @Test
  void theOutOfTreeRefusalBelongsToEditsOnly() throws Exception {
    termOutsideTheTree = new String[] { "10 Días", "Org B" };
    initializeFrom("{payment_deadlines:[{date:'2026-11-12'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals(10, header().getJSONObject("proposedPaymentTerms").getInt("days"),
        "initialization from the evidence is never refused");
  }
  // ---- D22: a printed due date the supplier's fixed pay days cannot produce

  @Test
  void aPrintedDueDateTheFixedPayDayCannotProduceGetsNoNewTermProposalAndTheSupplierChainApplies()
      throws Exception {
    // invoice 2026-11-02, printed 2026-11-20: an "18 days" term would give the 15th of December
    supplierPaysOnDay(15);
    initializeFrom("{payment_deadlines:[{date:'2026-11-20'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertTrue(header().isNull("proposedPaymentTerms"), "no new term for an unreachable date");
    assertEquals("PT1", header().getJSONObject("paymentTerms").getString("id"),
        "the supplier's own term");
    assertEquals("2026-11-15", header().getString("dueDate"), "the native date for that term");
    assertEquals("2026-11-20", header().getString("printedDueDate"));
    assertTrue(header().getBoolean("printedDueUnreachable"));
    assertFalse(header().getBoolean("dueDateShifted"));
  }

  @Test
  void aPrintedDueDateTheFixedPayDayDoesProduceKeepsItsProposalWithoutTheNotice() throws Exception {
    supplierPaysOnDay(15);
    // 2026-11-02 + 43 days is Tuesday 2026-12-15: the vendor's own pay day, so nothing moves it
    initializeFrom("{payment_deadlines:[{date:'2026-12-15'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals(43, header().getJSONObject("proposedPaymentTerms").getInt("days"));
    assertEquals("2026-12-15", header().getString("dueDate"));
    assertFalse(header().getBoolean("printedDueUnreachable"));
  }

  @Test
  void anUnreachablePrintedDateStillFallsBackToTheSupplierTermWhenAnExistingTermMatchesItsDays()
      throws Exception {
    supplierPaysOnDay(15);
    simpleTermsByDays.put(18L, term("PT18", "18 Días", 18, true, false, false));
    initializeFrom("{payment_deadlines:[{date:'2026-11-20'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals("PT1", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-15", header().getString("dueDate"));
  }

  @Test
  void anUnreachablePrintedDateOfASupplierWithNoUsableTermLeavesTheFieldsEmptyWithoutTheNotice()
      throws Exception {
    supplierPaysOnDay(15);
    vendorTermId = null;
    defaultTerm = null;
    initializeFrom("{payment_deadlines:[{date:'2026-11-20'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertTrue(header().isNull("paymentTerms"));
    assertTrue(header().isNull("proposedPaymentTerms"));
    assertTrue(header().isNull("dueDate"));
    assertFalse(header().getBoolean("printedDueUnreachable"), "there is no due date to explain");
  }

  @Test
  void theUnreachableNoticeIsClearedByAnExplicitPaymentEdit() throws Exception {
    supplierPaysOnDay(15);
    initializeFrom("{payment_deadlines:[{date:'2026-11-20'}]}");
    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));
    assertTrue(header().getBoolean("printedDueUnreachable"));

    assertSaved(apply("{op:'setHeader',paymentTermId:'PT1'}"));

    assertFalse(header().getBoolean("printedDueUnreachable"));
  }

  // ---- D23: «al contado» is 0 days

  @Test
  void aCashPaymentPrintedAsZeroDaysResolvesToTheImmediateTermDueOnTheInvoiceDate()
      throws Exception {
    simpleTermsByDays.put(0L, term("PT0", "Inmediato", 0, true, false, false));
    initializeFrom("{payment_terms_raw:'Pago al contado',"
        + "payment_deadlines:[{source:'al contado',date:null,days:0}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals("PT0", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-02", header().getString("dueDate"));
    assertEquals("Pago al contado", header().getString("printedPaymentTerms"));
    assertFalse(header().getBoolean("mixedPaymentSchedule"), "one installment of zero days");
  }

  @Test
  void aSingleTextWithAMethodAndDaysGivesTheMethodAndTheThirtyDayTermAtOnce() throws Exception {
    simpleTermsByDays.put(30L, term("PT30", "30 Días", 30, true, false, true));
    initializeFrom("{payment_terms_raw:'Transferencia a 30 días',"
        + "payment_deadlines:[{source:'30 días',date:null,days:30}]}");
    // initializeFrom() already built the pending document: edit that one, not a new one.
    JSONObject stored = pending.getJSONObject("header");
    for (String key : new String[] { "paymentMethod", "paymentMethodSource", "paymentMethodRaw" }) {
      stored.remove(key);
    }

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals("PT30", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals("PM3", header().getJSONObject("paymentMethod").getString("id"));
    assertEquals("printed", header().getString("paymentMethodSource"));
  }

  // -------------------------------------------- a stored proposal is read again (ETP-6360 F1)

  private void storeProposalOf5Days() throws Exception {
    JSONObject head = headerOfDoc();
    head.put("paymentTerms", JSONObject.NULL).put("dueDate", "2026-11-07")
        .put("proposedPaymentTerms", op("{name:'5 Días',days:5,scopeKey:'C:O'}"))
        .put("originalPayment", op("{dueDate:'2026-11-07'}"));
  }

  @Test
  void readingAStoredProposalSwitchesToTheTermAnotherConfirmationCreatedMeanwhile()
      throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    storeProposalOf5Days();

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    JSONObject head = pending.getJSONObject("header");
    assertEquals("PT5", head.getJSONObject("paymentTerms").getString("id"));
    assertEquals("5 Días", head.getJSONObject("paymentTerms").getString("name"));
    assertTrue(head.isNull("proposedPaymentTerms"), "nothing is left to create");
    assertEquals("2026-11-09", head.getString("dueDate"), "the native date of the real term");
    assertEquals("2026-11-07", head.getJSONObject("originalPayment").getString("dueDate"),
        "the AI proposal is history, not rewritten");
    assertFalse(state.adjusted, "it is not a user edit");
    verify(dal, never()).save(any());
  }

  @Test
  void aProposalNobodyHasCreatedYetIsLeftAsItIs() throws Exception {
    storeProposalOf5Days();

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    JSONObject head = pending.getJSONObject("header");
    assertTrue(head.isNull("paymentTerms"));
    assertEquals(5, head.getJSONObject("proposedPaymentTerms").getInt("days"));
    assertEquals("2026-11-07", head.getString("dueDate"));
  }

  @Test
  void aProposalThatOnlyAnInactiveTermMatchesStaysAProposalToReactivate() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, false, false, true));
    storeProposalOf5Days();

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    assertTrue(pending.getJSONObject("header").isNull("paymentTerms"));
    assertEquals(5, pending.getJSONObject("header").getJSONObject("proposedPaymentTerms")
        .getInt("days"));
    assertTrue(pending.getJSONObject("header").getJSONObject("proposedPaymentTerms")
        .getBoolean("reactivate"), "an older stored proposal is marked when it is read (D24)");
    assertEquals("5 Días", pending.getJSONObject("header").getJSONObject("proposedPaymentTerms")
        .getString("name"), "the notice names the term that will be reactivated");
  }

  @Test
  void anEditStoresTheProposalAsItWasAndTheNextReadResolvesItAgain() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    storeProposalOf5Days();

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals(5, header().getJSONObject("proposedPaymentTerms").getInt("days"));
    assertEquals("2026-11-07", header().getString("dueDate"));
  }

  @Test
  void aProposalWhoseTermNowExistsOutsideTheOrganizationTreeIsDroppedWithTheEditsRefusal()
      throws Exception {
    termOutsideTheTree = new String[] { "5 Días", "Org B" };
    storeProposalOf5Days();

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    JSONObject head = pending.getJSONObject("header");
    assertTrue(head.isNull("proposedPaymentTerms"), "the review stops saying it will be created");
    assertTrue(head.isNull("paymentTerms"));
    JSONObject error = head.getJSONObject("paymentError");
    assertEquals("payment_term_out_of_org", error.getString("code"));
    assertEquals("5 Días", error.getString("termName"));
    assertEquals("Org B", error.getString("orgName"));
    assertEquals("2026-11-07", head.getString("dueDate"));
  }

  @Test
  void anInTreeTermWinsOverOneOutsideTheTreeWhenAProposalIsRead() throws Exception {
    termOutsideTheTree = new String[] { "5 Días", "Org B" };
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    storeProposalOf5Days();

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    JSONObject head = pending.getJSONObject("header");
    assertEquals("PT5", head.getJSONObject("paymentTerms").getString("id"));
    assertFalse(head.has("paymentError"));
  }

  @Test
  void anOpenProposalWithNoTermAnywhereHasNoError() throws Exception {
    storeProposalOf5Days();

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    assertFalse(pending.getJSONObject("header").has("paymentError"));
    assertEquals(5, pending.getJSONObject("header").getJSONObject("proposedPaymentTerms")
        .getInt("days"));
  }

  // The proposal's stored date is the one of the term to be created (next business day on):
  // 2026-11-02 + 5 is Saturday, so Monday. A term created by hand meanwhile without the setting
  // shows Saturday on the review.
  @Test
  void confirmingAProposalAcceptsTheDateOfTheTermThatNowExistsLikeTheReviewShowsIt()
      throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, false));
    storeProposalOf5Days();
    JSONObject head = pending.getJSONObject("header").put("dueDate", "2026-11-09");

    InvoiceInboxPaymentTerms.resolveForConfirmation(head, row);

    assertEquals("PT5", head.getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-07", head.getString("dueDate"));
  }

  @Test
  void confirmingAProposalWithADateNeitherTheProposalNorTheTermProducesIsRefused()
      throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, false));
    storeProposalOf5Days();
    JSONObject head = pending.getJSONObject("header").put("dueDate", "2026-11-10");

    org.junit.jupiter.api.Assertions.assertThrows(InvoiceInboxConfirmWork.Stop.class,
        () -> InvoiceInboxPaymentTerms.resolveForConfirmation(head, row));
  }

  @Test
  void confirmingAStoredRealTermStillRefusesADateItNoLongerProduces() throws Exception {
    JSONObject head = headerOfDoc().put("dueDate", "2026-11-04");

    org.junit.jupiter.api.Assertions.assertThrows(InvoiceInboxConfirmWork.Stop.class,
        () -> InvoiceInboxPaymentTerms.resolveForConfirmation(head, row));
  }

  @Test
  void aConfirmedDocumentsProposalIsNeverRead() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    storeProposalOf5Days();
    org.mockito.Mockito.when(row.getInvoice()).thenReturn(
        mock(org.openbravo.model.common.invoice.Invoice.class));

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    assertTrue(pending.getJSONObject("header").isNull("paymentTerms"));
  }

  // ---------------------------- the term of a supplier without one (ETP-6360 F2)

  private void aLinkedSupplierWithNoTermOfItsOwn(String headerDefaultId) throws Exception {
    vendorTermId = null;
    defaultTerm = null;
    headerDefaultTermId = headerDefaultId;
    initializeFrom("{}");
  }

  @Test
  void aSupplierWithNoTermAndNoDefaultGetsTheTermThePurchaseInvoiceHeaderShows()
      throws Exception {
    aLinkedSupplierWithNoTermOfItsOwn("PTH");
    termsById.put("PTH", term("PTH", "1 Día", 1, true, false, false));

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals("PTH", header().getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-03", header().getString("dueDate"));
  }

  @Test
  void theClientsDefaultTermStillComesBeforeTheHeadersFirstOption() throws Exception {
    aLinkedSupplierWithNoTermOfItsOwn("PTH");
    termsById.put("PTH", term("PTH", "1 Día", 1, true, false, false));
    defaultTerm = term("PT30", "30 Días", 30, true, false, false);

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals("PT30", header().getJSONObject("paymentTerms").getString("id"));
  }

  @Test
  void theSuppliersOwnTermStillComesFirst() throws Exception {
    aLinkedSupplierWithNoTermOfItsOwn("PTH");
    vendorTermId = "PT9";
    termsById.put("PT9", term("PT9", "Net 9", 9, true, false, false));

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals("PT9", header().getJSONObject("paymentTerms").getString("id"));
  }

  @Test
  void aHeaderFirstOptionTheInboxCannotOfferLeavesTheFieldEmpty() throws Exception {
    aLinkedSupplierWithNoTermOfItsOwn("PTI");
    termsById.put("PTI", term("PTI", "Split", 9, true, true, false));

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertTrue(header().isNull("paymentTerms"), "an installment term is not offered (D8)");
    assertTrue(header().isNull("proposedPaymentTerms"));
    assertTrue(header().isNull("dueDate"));
  }

  @Test
  void anInactiveHeaderFirstOptionLeavesTheFieldEmpty() throws Exception {
    aLinkedSupplierWithNoTermOfItsOwn("PTX");
    termsById.put("PTX", term("PTX", "Old", 9, false, false, false));

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertTrue(header().isNull("paymentTerms"));
  }

  @Test
  void aNewSupplierNeverGetsTheHeaderFirstOptionEither() throws Exception {
    aLinkedSupplierWithNoTermOfItsOwn("PTH");
    termsById.put("PTH", term("PTH", "1 Día", 1, true, false, false));
    use(pending).getJSONObject("header").put("vendor", op(
        "{state:'new',candidates:[],extracted:{name:'ACME SL',taxId:'B1'}}"));

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertTrue(header().isNull("paymentTerms"));
    assertTrue(header().isNull("dueDate"));
  }

  @Test
  void aVendorChangeToASupplierWithNoTermAlsoFallsBackToTheHeaderFirstOption() throws Exception {
    vendorTermId = null;
    defaultTerm = null;
    headerDefaultTermId = "PTH";
    termsById.put("PTH", term("PTH", "1 Día", 1, true, false, false));

    assertSaved(apply("{op:'selectVendor',id:'V2'}"));

    assertEquals("PTH", header().getJSONObject("paymentTerms").getString("id"));
  }

  // ---------------------------- why the due date moved (ETP-6360 F3)

  @Test
  void aTypedWeekendDateIsRememberedAndTheShiftIsFlaggedAsTheCause() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));

    // 2026-11-02 + 5 is Saturday: the term moves it to Monday
    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-07'}"));

    assertEquals("2026-11-07", header().getString("requestedDueDate"));
    assertTrue(header().getBoolean("dueDateShifted"));
    assertEquals("2026-11-09", header().getString("dueDate"));
  }

  @Test
  void aTypedBusinessDayIsRememberedButNothingIsShifted() throws Exception {
    simpleTermsByDays.put(7L, term("PT7", "7 Días", 7, true, false, true));

    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-09'}"));

    assertEquals("2026-11-09", header().getString("requestedDueDate"));
    assertFalse(header().getBoolean("dueDateShifted"));
  }

  @Test
  void aTermWithoutNextBusinessDayDoesNotShiftAWeekendDate() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, false));

    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-07'}"));

    assertEquals("2026-11-07", header().getString("dueDate"));
    assertFalse(header().getBoolean("dueDateShifted"));
  }

  @Test
  void aProposalOfANewTermFlagsTheShiftToo() throws Exception {
    // no 5-day term yet: the one to create gets the default next business day setting
    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-07'}"));

    assertTrue(header().isNull("paymentTerms"));
    assertEquals("2026-11-07", header().getString("requestedDueDate"));
    assertEquals(header().getString("dueDate").equals("2026-11-09"),
        header().getBoolean("dueDateShifted"));
  }

  @Test
  void pickingATermDirectlyClearsTheRequestedDateAndTheFlag() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    apply("{op:'setHeader',dueDate:'2026-11-07'}");
    assertTrue(header().getBoolean("dueDateShifted"));

    assertSaved(apply("{op:'setHeader',paymentTermId:'PT1'}"));

    assertTrue(header().isNull("requestedDueDate"));
    assertFalse(header().getBoolean("dueDateShifted"));
  }

  @Test
  void anInvoiceDateChangeClearsTheExplanation() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    apply("{op:'setHeader',dueDate:'2026-11-07'}");

    assertSaved(apply("{op:'setHeader',invoiceDate:'2026-11-09'}"));

    assertTrue(header().isNull("requestedDueDate"));
    assertFalse(header().getBoolean("dueDateShifted"));
  }

  @Test
  void aPrintedWeekendDateOnANextBusinessDayTermFlagsTheShiftWithoutARequestedDate()
      throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    initializeFrom("{payment_deadlines:[{date:'2026-11-07'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertTrue(header().isNull("requestedDueDate"), "nothing was typed");
    assertEquals("2026-11-07", header().getString("printedDueDate"));
    assertTrue(header().getBoolean("dueDateShifted"));
    assertEquals("2026-11-09", header().getString("dueDate"));
  }

  @Test
  void aPrintedDateThatDiffersForAnotherReasonIsNotFlagged() throws Exception {
    // the printed date is a business day: the shown date is the same, nothing to explain
    simpleTermsByDays.put(7L, term("PT7", "7 Días", 7, true, false, true));
    initializeFrom("{payment_deadlines:[{date:'2026-11-09'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertFalse(header().getBoolean("dueDateShifted"));
  }

  @Test
  void typingTheDateTheFieldAlreadyShowsDropsTheStaleExplanationWithoutMarkingTheDocument()
      throws Exception {
    // both days resolve to the same term and the same native date: the payment state is equal
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    simpleTermsByDays.put(7L, term("PT5", "5 Días", 5, true, false, true));
    apply("{op:'setHeader',dueDate:'2026-11-07'}");
    assertTrue(header().getBoolean("dueDateShifted"));
    state.adjusted = false;

    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-09'}"));

    assertEquals("2026-11-09", header().getString("requestedDueDate"));
    assertFalse(header().getBoolean("dueDateShifted"));
    assertFalse(state.adjusted, "an equivalent payment value is not an edit");
  }

  // ---------------------------- the edges of the days range (ETP-6360)

  /** Moves the invoice date, then types a due date, in one request. */
  private NeoResponse applyInvoiceDateThenDueDate(String invoiceDate, String dueDate)
      throws Exception {
    return apply("{op:'setHeader',invoiceDate:'" + invoiceDate + "'}",
        "{op:'setHeader',dueDate:'" + dueDate + "'}");
  }

  @Test
  void theZeroDayTermDoesNotMoveToTheNextBusinessDay() {
    assertFalse(com.etendoerp.go.schemaforge.handlers.PaymentTermCreateDefaults
        .defaultNextBusinessDay(0), "«Inmediato» is due the very day of the invoice");
    assertTrue(com.etendoerp.go.schemaforge.handlers.PaymentTermCreateDefaults
        .defaultNextBusinessDay(1));
  }

  @Test
  void aDueDateEqualToTheInvoiceDateProposesTheImmediateTermDueThatSameDay() throws Exception {
    assertSaved(apply("{op:'setHeader',dueDate:'2026-11-02'}"));

    assertTrue(header().isNull("paymentTerms"));
    JSONObject proposed = header().getJSONObject("proposedPaymentTerms");
    assertEquals("Inmediato", proposed.getString("name"));
    assertEquals(0, proposed.getInt("days"));
    assertEquals("2026-11-02", header().getString("dueDate"), "due on the invoice date");
  }

  @Test
  void aZeroDayProposalKeepsAWeekendInvoiceDateBecauseItNeverShifts() throws Exception {
    // 2026-11-07 is a Saturday: a next-business-day term would move the date to Monday
    assertSaved(applyInvoiceDateThenDueDate("2026-11-07", "2026-11-07"));

    assertEquals(0, header().getJSONObject("proposedPaymentTerms").getInt("days"));
    assertEquals("2026-11-07", header().getString("dueDate"));
    assertFalse(header().getBoolean("dueDateShifted"), "the 0-day term has no shift to explain");
  }

  @Test
  void aOneDayProposalOnTheSameWeekendDoesShiftSoTheZeroDayFlagIsTheOnlyDifference()
      throws Exception {
    // Friday 2026-11-06 + 1 is Saturday: the proposed 1-day term has next business day on
    assertSaved(applyInvoiceDateThenDueDate("2026-11-06", "2026-11-07"));

    assertEquals(1, header().getJSONObject("proposedPaymentTerms").getInt("days"));
    assertEquals("2026-11-09", header().getString("dueDate"));
    assertTrue(header().getBoolean("dueDateShifted"));
  }

  @Test
  void aNewNumberOfZeroDaysIsAValidImmediateTerm() throws Exception {
    assertSaved(apply("{op:'setHeader',newPaymentTermDays:0}"));

    assertEquals("Inmediato", header().getJSONObject("proposedPaymentTerms").getString("name"));
    assertEquals("2026-11-02", header().getString("dueDate"));
  }

  @Test
  void theLastValidDayCountIs365AndOneMoreIsAnInvalidValueAtEdit() throws Exception {
    assertSaved(apply("{op:'setHeader',dueDate:'2027-11-02'}"));
    assertEquals(365, header().getJSONObject("proposedPaymentTerms").getInt("days"));
    assertEquals("365 Días", header().getJSONObject("proposedPaymentTerms").getString("name"));
    String before = commit();

    assertRefusal(apply("{op:'setHeader',dueDate:'2027-11-03'}"), 422, "invalid_value");
    assertRefusal(apply("{op:'setHeader',newPaymentTermDays:366}"), 422, "invalid_value");
    assertEquals(before, state.currentData, "a refused edit leaves the document as it was");
  }

  @Test
  void aNewNumberOfExactly365DaysIsAccepted() throws Exception {
    assertSaved(apply("{op:'setHeader',newPaymentTermDays:365}"));

    assertEquals(365, header().getJSONObject("proposedPaymentTerms").getInt("days"));
  }

  @Test
  void aPrintedDueDate365DaysAwayStartsAsAProposal() throws Exception {
    initializeFrom("{payment_deadlines:[{date:'2027-11-02'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertEquals(365, header().getJSONObject("proposedPaymentTerms").getInt("days"));
    assertEquals("2027-11-02", header().getString("dueDate"));
  }

  @Test
  void aPrintedDueDate366DaysAwayLeavesTheFieldEmptyAtInitialization() throws Exception {
    initializeFrom("{payment_deadlines:[{date:'2027-11-03'}]}");

    assertSaved(apply("{op:'setHeader',documentNo:'FC-2'}"));

    assertTrue(header().isNull("paymentTerms"));
    assertTrue(header().isNull("proposedPaymentTerms"));
    assertTrue(header().isNull("dueDate"));
    assertEquals("2027-11-03", header().getString("printedDueDate"), "the printed date is kept");
  }

  // ---------------------------- reading a proposal whose due date was already explained

  private void storeShiftedProposalOf5Days() throws Exception {
    storeProposalOf5Days();
    pending.getJSONObject("header").put("dueDate", "2026-11-09")
        .put("requestedDueDate", "2026-11-07").put("dueDateShifted", true);
  }

  @Test
  void readingAProposalKeepsTheShiftExplanationWhenTheNewTermStillShiftsTheTypedDate()
      throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    storeShiftedProposalOf5Days();

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    JSONObject head = pending.getJSONObject("header");
    assertEquals("PT5", head.getJSONObject("paymentTerms").getString("id"));
    assertEquals("2026-11-09", head.getString("dueDate"));
    assertTrue(head.getBoolean("dueDateShifted"));
  }

  @Test
  void readingAProposalDropsTheShiftExplanationWhenTheNewTermNoLongerShiftsTheDate()
      throws Exception {
    // a term created by hand meanwhile without the next business day setting: Saturday stays
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, false));
    storeShiftedProposalOf5Days();

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    JSONObject head = pending.getJSONObject("header");
    assertEquals("2026-11-07", head.getString("dueDate"));
    assertFalse(head.getBoolean("dueDateShifted"), "the date equals the typed one now");
  }

  @Test
  void readingAProposalNeverStartsAnExplanationThatWasNotThere() throws Exception {
    simpleTermsByDays.put(5L, term("PT5", "5 Días", 5, true, false, true));
    storeShiftedProposalOf5Days();
    pending.getJSONObject("header").put("dueDateShifted", false);

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    assertFalse(pending.getJSONObject("header").getBoolean("dueDateShifted"));
  }

  @Test
  void readingAProposalWithDaysOutsideTheRangeLeavesItUntouched() throws Exception {
    simpleTermsByDays.put(366L, term("PT366", "366 Días", 366, true, false, true));
    JSONObject head = headerOfDoc();
    head.put("paymentTerms", JSONObject.NULL).put("dueDate", "2027-11-03")
        .put("proposedPaymentTerms", op("{name:'366 Días',days:366,scopeKey:'C:O'}"));

    InvoiceInboxPaymentTerms.refreshProposal(pending, row);

    assertTrue(pending.getJSONObject("header").isNull("paymentTerms"));
    assertEquals(366, pending.getJSONObject("header").getJSONObject("proposedPaymentTerms")
        .getInt("days"));
  }

  // ── payment method: setHeader.paymentMethodId ──────────────────────────────────────────────

  @Test
  void choosingAPaymentMethodStoresItAsManualAndKeepsThePaymentTerm() throws Exception {
    NeoResponse response = apply("{op:'setHeader',paymentMethodId:'PM2'}");

    assertEquals(200, response.getHttpStatus());
    assertEquals("PM2", header().getJSONObject("paymentMethod").getString("id"));
    assertEquals("manual", header().getString("paymentMethodSource"));
    assertEquals("PT1", header().getJSONObject("paymentTerms").getString("id"),
        "the method never touches the term");
  }

  @Test
  void anUnusablePaymentMethodIsAnInvalidValueAndNothingIsWritten() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',paymentMethodId:'NOPE'}");

    assertRefusal(response, 422, "invalid_value");
    assertTrue(response.getBody().toString().contains("paymentMethodId"));
    assertNothingWritten(before);
  }

  @Test
  void aMalformedPaymentMethodIdIsAnInvalidRequest() throws Exception {
    String before = commit();

    NeoResponse response = apply("{op:'setHeader',paymentMethodId:123}");

    assertRefusal(response, 400, "invalid_request");
    assertNothingWritten(before);
  }

  @Test
  void clearingThePaymentMethodLeavesItEmptyAndMarksTheClear() throws Exception {
    apply("{op:'setHeader',paymentMethodId:'PM1'}");

    apply("{op:'setHeader',paymentMethodId:null}");

    assertTrue(header().isNull("paymentMethod"));
    assertTrue(header().isNull("paymentMethodSource"));
    assertTrue(header().getBoolean("paymentMethodCleared"));
  }

  @Test
  void aManualPaymentMethodSurvivesAVendorChangeWhileAnotherIsRecomputed() throws Exception {
    methodHistory = List.of("PM3", "PM3", "PM3");
    apply("{op:'setHeader',paymentMethodId:'PM2'}");

    apply("{op:'selectVendor',id:'V2'}");

    assertEquals("PM2", header().getJSONObject("paymentMethod").getString("id"));
    assertEquals("manual", header().getString("paymentMethodSource"));
  }

  @Test
  void replacingAShownPaymentMethodMarksTheDocumentAdjusted() throws Exception {
    headerOfDoc().put("paymentMethod", op("{id:'PM1',name:'Efectivo'}"))
        .put("paymentMethodSource", "printed").put("paymentMethodRaw", "Efectivo")
        .put("paymentMethodCandidates", new JSONArray());

    apply("{op:'setHeader',paymentMethodId:'PM2'}");

    assertTrue(state.adjusted);
  }

  @Test
  void fillingAnEmptyPaymentMethodDoesNotMarkTheDocumentAdjusted() throws Exception {
    headerOfDoc().put("paymentMethod", JSONObject.NULL).put("paymentMethodSource", JSONObject.NULL)
        .put("paymentMethodRaw", "Bizum").put("paymentMethodCandidates", new JSONArray());

    apply("{op:'setHeader',paymentMethodId:'PM2'}");

    assertFalse(state.adjusted);
    assertEquals("PM2", header().getJSONObject("paymentMethod").getString("id"));
  }
}
