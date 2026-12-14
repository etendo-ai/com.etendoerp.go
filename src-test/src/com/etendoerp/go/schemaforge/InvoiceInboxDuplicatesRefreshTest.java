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

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.dal.service.OBQuery;
import org.openbravo.model.ad.system.Client;

import com.etendoerp.go.schemaforge.data.IncomingDocument;

/**
 * The in-inbox duplicate warning asked again when a document is opened (ETP-6361): the document
 * answered follows the inbox as it is now, one bounded query, only the organizations the role can
 * read, and nothing written.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxDuplicates
 */
class InvoiceInboxDuplicatesRefreshTest {

  private static final String DUPLICATE_NOTICE = "duplicate_in_inbox";

  private static JSONObject document(String notices) throws Exception {
    return new JSONObject("{version:1,header:{vendor:{state:'linked',id:'V1'},documentNo:'F-1',"
        + "duplicate:{state:'none',invoices:[],inbox:[{id:'OLD',fileName:'old.pdf'}]}},"
        + "lines:[],notices:" + notices + "}");
  }

  private static JSONArray found() throws Exception {
    return new JSONArray("[{id:'D1',fileName:'twin.pdf'}]");
  }

  private static List<String> notices(JSONObject document) throws Exception {
    JSONArray array = document.getJSONArray("notices");
    java.util.ArrayList<String> out = new java.util.ArrayList<>();
    for (int i = 0; i < array.length(); i++) {
      out.add(array.getString(i));
    }
    return out;
  }

  @Test
  @DisplayName("a twin found now is listed and the notice is added once, keeping the other notices")
  void aTwinFoundNowIsListed() throws Exception {
    JSONObject document = document("['vendor_address_missing']");

    InvoiceInboxDuplicates.replaceInbox(document, found());

    assertEquals("twin.pdf", document.getJSONObject("header").getJSONObject("duplicate")
        .getJSONArray("inbox").getJSONObject(0).getString("fileName"));
    assertEquals(List.of("vendor_address_missing", DUPLICATE_NOTICE), notices(document));

    InvoiceInboxDuplicates.replaceInbox(document, found());
    assertEquals(List.of("vendor_address_missing", DUPLICATE_NOTICE), notices(document),
        "asking twice does not repeat the notice");
  }

  @Test
  @DisplayName("a twin discarded since the worker ran no longer warns: list and notice are removed")
  void aDiscardedTwinNoLongerWarns() throws Exception {
    JSONObject document = document("['" + DUPLICATE_NOTICE + "','vendor_address_missing']");

    InvoiceInboxDuplicates.replaceInbox(document, new JSONArray());

    assertEquals(0, document.getJSONObject("header").getJSONObject("duplicate")
        .getJSONArray("inbox").length());
    assertEquals(List.of("vendor_address_missing"), notices(document));
  }

  @Test
  @DisplayName("a document without a duplicate block or notices gets them")
  void missingBlocksAreCreated() throws Exception {
    JSONObject document = new JSONObject("{header:{documentNo:'F-1'}}");

    InvoiceInboxDuplicates.replaceInbox(document, found());

    assertEquals(1, document.getJSONObject("header").getJSONObject("duplicate")
        .getJSONArray("inbox").length());
    assertEquals(List.of(DUPLICATE_NOTICE), notices(document));
  }

  @Test
  @DisplayName("a document without a header is left alone")
  void noHeaderNoChange() throws Exception {
    JSONObject document = new JSONObject("{lines:[]}");

    InvoiceInboxDuplicates.replaceInbox(document, found());

    assertEquals("{\"lines\":[]}", document.toString());
  }

  @Test
  @DisplayName("refreshForOpen asks for the organizations the role can read, with at most fifty rows")
  void refreshForOpenUsesTheReadableOrganizationsAndTheCap() throws Exception {
    OBDal dal = mock(OBDal.class);
    OBContext obContext = mock(OBContext.class);
    when(obContext.getReadableOrganizations()).thenReturn(new String[] { "ORG1", "ORG2" });
    @SuppressWarnings("unchecked")
    OBQuery<IncomingDocument> query = mock(OBQuery.class);
    IncomingDocument twin = mock(IncomingDocument.class);
    when(twin.getId()).thenReturn("D1");
    when(twin.getFileName()).thenReturn("twin.pdf");
    when(query.list()).thenReturn(List.of(twin));
    when(dal.createQuery(eq(IncomingDocument.class), anyString())).thenReturn(query);
    IncomingDocument row = mock(IncomingDocument.class);
    Client client = mock(Client.class);
    when(client.getId()).thenReturn("C1");
    when(row.getClient()).thenReturn(client);
    when(row.getId()).thenReturn("R1");
    JSONObject document = document("[]");

    try (MockedStatic<OBDal> dalStatic = mockStatic(OBDal.class);
        MockedStatic<OBContext> context = mockStatic(OBContext.class)) {
      dalStatic.when(OBDal::getInstance).thenReturn(dal);
      context.when(OBContext::getOBContext).thenReturn(obContext);

      InvoiceInboxDuplicates.refreshForOpen(row, document);
    }

    verify(query).setNamedParameter("organizations", List.of("ORG1", "ORG2"));
    verify(query).setMaxResult(InvoiceInboxDuplicates.MAX_RESULTS);
    assertEquals(50, InvoiceInboxDuplicates.MAX_RESULTS);
    verify(dal, never()).save(any());
    assertEquals("twin.pdf", document.getJSONObject("header").getJSONObject("duplicate")
        .getJSONArray("inbox").getJSONObject(0).getString("fileName"));
    assertTrue(notices(document).contains(DUPLICATE_NOTICE));
    assertFalse(document.getJSONObject("header").getJSONObject("duplicate").getJSONArray("inbox")
        .toString().contains("OLD"));
  }
}
