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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The order of the invoice inbox list: {@code PROCESSING} first, the requested sort next with the
 * empty values last in both directions, then the newest first and the id. Pure: no database.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxListOrder
 */
class InvoiceInboxListOrderTest {

  private static final String PROCESSING_FIRST =
      "case when e.status = 'PROCESSING' then 0 else 1 end asc";
  private static final String TAIL = "e.creationDate desc, e.id asc";

  @Test
  @DisplayName("without a sort the order is processing first, then the newest first")
  void defaultOrder() {
    String expected = PROCESSING_FIRST + ", " + TAIL;
    assertEquals(expected, InvoiceInboxListOrder.orderBy(null));
    assertEquals(expected, InvoiceInboxListOrder.orderBy(""));
    assertEquals(expected, InvoiceInboxListOrder.orderBy("  "));
  }

  @Test
  @DisplayName("an ascending text sort puts empty or blank values last and compares lower case")
  void ascendingTextSort() {
    String order = InvoiceInboxListOrder.orderBy("fileName");

    assertEquals(PROCESSING_FIRST
        + ", case when lower(e.fileName) is null or trim(lower(e.fileName)) = '' then 1 else 0 end asc"
        + ", lower(e.fileName) asc, " + TAIL, order);
  }

  @Test
  @DisplayName("a descending sort keeps the empties last, a non-text one only checks null")
  void descendingKeepsEmptiesLast() {
    String order = InvoiceInboxListOrder.orderBy("-grandTotalAmount");

    assertEquals(PROCESSING_FIRST
        + ", case when e.grandTotalAmount is null then 1 else 0 end asc"
        + ", e.grandTotalAmount desc, " + TAIL, order);
  }

  @Test
  @DisplayName("the upload date sorts on the creation date")
  void uploadDate() {
    String order = InvoiceInboxListOrder.orderBy("-created");

    assertTrue(order.contains("e.creationDate desc, e.creationDate desc"), order);
  }

  @Test
  @DisplayName("the vendor sorts by the linked vendor name, else the extracted name")
  void vendorColumn() {
    String order = InvoiceInboxListOrder.orderBy("businessPartner");

    assertTrue(order.contains("coalesce((select lower(bp.name) from BusinessPartner bp"
        + " where bp.id = e.businessPartner.id), lower(e.extractedName)) asc"), order);
  }

  @Test
  @DisplayName("several keys keep their order, up to three, repeated ones count once")
  void severalKeys() {
    String order = InvoiceInboxListOrder.orderBy("status,-invoiceDate,sender,errorCode,status");

    int status = order.indexOf("e.status asc, ");
    int invoiceDate = order.indexOf("e.invoiceDate desc");
    int sender = order.indexOf("lower(e.sender) asc");
    assertTrue(status > 0 && status < invoiceDate && invoiceDate < sender, order);
    assertFalse(order.contains("e.errorCode"), "the fourth key is not honoured");
    assertEquals(order.indexOf("e.status asc, "), order.lastIndexOf("e.status asc, "));
  }

  @Test
  @DisplayName("an unknown key, an injection attempt or a property path never reaches the query")
  void unknownKeysAreIgnored() {
    String expected = PROCESSING_FIRST + ", " + TAIL;

    assertEquals(expected, InvoiceInboxListOrder.orderBy("bogus"));
    assertEquals(expected, InvoiceInboxListOrder.orderBy("-organization.name"));
    assertEquals(expected, InvoiceInboxListOrder.orderBy("x; delete from ETGO_Incoming_Document"));
    assertEquals(expected, InvoiceInboxListOrder.orderBy("e.id) desc, (select 1"));
  }

  @Test
  @DisplayName("a valid key next to an unknown one keeps the valid one")
  void validAndUnknown() {
    String order = InvoiceInboxListOrder.orderBy("zzz,-source");

    assertTrue(order.contains("e.source desc"), order);
    assertFalse(order.contains("zzz"), order);
  }
}
