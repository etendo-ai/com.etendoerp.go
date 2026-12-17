/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mockStatic;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import com.etendoerp.go.common.GoRuntimeProperties;

/**
 * The two inbox settings (ETP-6615): the worker threads and the OCR time budget. A value outside the
 * accepted range, blank or not a whole number never reaches the worker: it falls back to the default.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxSettings
 */
class InvoiceInboxSettingsTest {

  private static final String KEY = "some.key";

  @Test
  @DisplayName("the keys, defaults and bounds are the documented ones")
  void documentedContract() {
    assertEquals("etendo.go.invoiceinbox.workers", InvoiceInboxSettings.PROP_WORKERS);
    assertEquals("ETGO_INVOICEINBOX_WORKERS", InvoiceInboxSettings.ENV_WORKERS);
    assertEquals(4, InvoiceInboxSettings.DEFAULT_WORKERS);
    assertEquals(1, InvoiceInboxSettings.MIN_WORKERS);
    assertEquals(16, InvoiceInboxSettings.MAX_WORKERS);
    assertEquals("etendo.go.invoiceinbox.ocr.budgetSeconds", InvoiceInboxSettings.PROP_OCR_BUDGET_SECONDS);
    assertEquals("ETGO_INVOICEINBOX_OCR_BUDGET_SECONDS", InvoiceInboxSettings.ENV_OCR_BUDGET_SECONDS);
    assertEquals(90, InvoiceInboxSettings.DEFAULT_OCR_BUDGET_SECONDS);
    assertEquals(20, InvoiceInboxSettings.MIN_OCR_BUDGET_SECONDS);
    assertEquals(300, InvoiceInboxSettings.MAX_OCR_BUDGET_SECONDS);
  }

  @ParameterizedTest(name = "workers \"{0}\" is accepted as is")
  @ValueSource(strings = { "1", "4", "16", " 8 ", "\t12\n" })
  void aValidWorkerCountIsKept(String raw) {
    assertEquals(Integer.parseInt(raw.trim()), InvoiceInboxSettings.parse(KEY, raw, 4, 1, 16));
  }

  @ParameterizedTest(name = "workers \"{0}\" falls back to the default")
  @NullSource
  @ValueSource(strings = { "", " ", "abc", "4.5", "1e1", "0", "-1", "17", "1000", "99999999999" })
  void anInvalidWorkerCountFallsBack(String raw) {
    assertEquals(4, InvoiceInboxSettings.parse(KEY, raw, 4, 1, 16));
  }

  @ParameterizedTest(name = "budget \"{0}\" is accepted as is")
  @ValueSource(strings = { "20", "90", "300", " 120 " })
  void aValidBudgetIsKept(String raw) {
    assertEquals(Integer.parseInt(raw.trim()), InvoiceInboxSettings.parse(KEY, raw, 90, 20, 300));
  }

  @ParameterizedTest(name = "budget \"{0}\" falls back to the default")
  @NullSource
  @ValueSource(strings = { "", "  ", "ninety", "19", "301", "0", "-90", "90s" })
  void anInvalidBudgetFallsBack(String raw) {
    assertEquals(90, InvoiceInboxSettings.parse(KEY, raw, 90, 20, 300));
  }

  @Test
  @DisplayName("workers() reads its property and env key, unset gives 4, a set value is validated")
  void workersReadsItsOwnKeys() {
    try (MockedStatic<GoRuntimeProperties> props = mockStatic(GoRuntimeProperties.class)) {
      props.when(() -> GoRuntimeProperties.readValue("etendo.go.invoiceinbox.workers",
          "ETGO_INVOICEINBOX_WORKERS", null)).thenReturn(null, "6", "0", "17", "x");

      assertEquals(4, InvoiceInboxSettings.workers());
      assertEquals(6, InvoiceInboxSettings.workers());
      assertEquals(4, InvoiceInboxSettings.workers());
      assertEquals(4, InvoiceInboxSettings.workers());
      assertEquals(4, InvoiceInboxSettings.workers());
    }
  }

  @Test
  @DisplayName("ocrBudgetSeconds() reads its property and env key, unset gives 90, a set value is validated")
  void budgetReadsItsOwnKeys() {
    try (MockedStatic<GoRuntimeProperties> props = mockStatic(GoRuntimeProperties.class)) {
      props.when(() -> GoRuntimeProperties.readValue("etendo.go.invoiceinbox.ocr.budgetSeconds",
          "ETGO_INVOICEINBOX_OCR_BUDGET_SECONDS", null)).thenReturn(null, "45", "10", "301", "");

      assertEquals(90, InvoiceInboxSettings.ocrBudgetSeconds());
      assertEquals(45, InvoiceInboxSettings.ocrBudgetSeconds());
      assertEquals(90, InvoiceInboxSettings.ocrBudgetSeconds());
      assertEquals(90, InvoiceInboxSettings.ocrBudgetSeconds());
      assertEquals(90, InvoiceInboxSettings.ocrBudgetSeconds());
    }
  }
}
