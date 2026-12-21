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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import javax.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;

import com.etendoerp.go.common.RequestTimingFilter;

/**
 * Slow-request detail of a NEO REST request.
 *
 * @covers com.etendoerp.go.schemaforge.NeoSlowRequestDetail
 */
class NeoSlowRequestDetailTest {

  // The separate-line attribute: NEO must not change the slow line itself.
  private static final String ATTR = RequestTimingFilter.SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE;

  private static NeoContext contextWith(Long millis) {
    NeoContext context = NeoContext.builder().httpMethod("DELETE").build();
    context.setAttribute(NeoSlowRequestDetail.REMOVE_MILLIS_ATTRIBUTE, millis);
    return context;
  }

  @Test
  void routeDetailNamesMethodSpecAndEntity() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    NeoSlowRequestDetail.publishRoute(request, "DELETE", "contacts", "contact");
    org.mockito.Mockito.verify(request).setAttribute(ATTR,
        "neo method=DELETE spec=contacts entity=contact");
  }

  @Test
  void aBlankEntityIsOmitted() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    NeoSlowRequestDetail.publishRoute(request, "POST", "batch", null);
    org.mockito.Mockito.verify(request).setAttribute(ATTR, "neo method=POST spec=batch");
  }

  @Test
  void hostileValuesAreSanitizedAndBounded() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    NeoSlowRequestDetail.publishRoute(request, "GET", "a b\nc?id=1", "x".repeat(500));
    org.mockito.ArgumentCaptor<Object> captor = org.mockito.ArgumentCaptor.forClass(Object.class);
    org.mockito.Mockito.verify(request).setAttribute(anyString(), captor.capture());
    String detail = (String) captor.getValue();
    assertFalse(detail.contains("\n"));
    assertFalse(detail.contains(" b"));
    assertTrue(detail.length() < 200);
  }

  @Test
  void removeTimingIsAppendedToTheRouteDetail() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getAttribute(ATTR)).thenReturn("neo method=DELETE spec=contacts entity=contact");
    NeoSlowRequestDetail.appendRemoveTiming(request, contextWith(14000L));
    org.mockito.Mockito.verify(request).setAttribute(ATTR,
        "neo method=DELETE spec=contacts entity=contact remove=14000ms");
  }

  @Test
  void nothingIsAppendedWithoutTimingOrWithoutDetail() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getAttribute(ATTR)).thenReturn("neo method=GET spec=s");
    NeoSlowRequestDetail.appendRemoveTiming(request, contextWith(null));
    HttpServletRequest noDetail = mock(HttpServletRequest.class);
    NeoSlowRequestDetail.appendRemoveTiming(noDetail, contextWith(5L));
    NeoSlowRequestDetail.appendRemoveTiming(noDetail, null);
    org.mockito.Mockito.verify(request, org.mockito.Mockito.never()).setAttribute(anyString(),
        any());
    org.mockito.Mockito.verify(noDetail, org.mockito.Mockito.never()).setAttribute(anyString(),
        any());
  }

  @Test
  void aFailingRequestNeverPropagates() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    doThrow(new IllegalStateException("x")).when(request).setAttribute(anyString(), any());
    when(request.getAttribute(ATTR)).thenReturn("neo method=DELETE spec=s");
    assertDoesNotThrow(() -> {
      NeoSlowRequestDetail.publishRoute(request, "DELETE", "s", "e");
      NeoSlowRequestDetail.appendRemoveTiming(request, contextWith(1L));
    });
  }
}
