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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.base.weld.WeldUtils;
import org.openbravo.service.json.DefaultJsonDataService;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.util.NeoExtensionIndex;
import com.etendoerp.go.schemaforge.util.NeoHandlerLookup;

/**
 * Unit tests for {@link NeoReadPredicates} (ETP-5009): the single place every generic list read
 * asks an entity's customization for the predicates its rows must satisfy.
 *
 * @covers com.etendoerp.go.schemaforge.NeoReadPredicates
 */
@DisplayName("NeoReadPredicates — customization read predicates (ETP-5009)")
class NeoReadPredicatesTest {

  private static final String SPEC = "product";
  private static final String ENTITY = "product";
  private static final String QUALIFIER = "productDefaultsHandler";

  private static NeoContext context(String qualifier) {
    SFEntity sfEntity = mock(SFEntity.class);
    when(sfEntity.getJavaQualifier()).thenReturn(qualifier);
    return NeoContext.builder()
        .specName(SPEC).entityName(ENTITY)
        .httpMethod("GET").endpointType(NeoEndpointType.CRUD)
        .sfEntity(sfEntity)
        .build();
  }

  private static NeoHandler declaring(List<String> predicates) {
    NeoHandler customization = mock(NeoHandler.class);
    when(customization.readPredicates(any())).thenReturn(predicates);
    return customization;
  }

  // ---- resolve ----

  @Test
  @DisplayName("resolve — A null context declares nothing and resolves nothing")
  void resolveNullContextReturnsNull() {
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      assertNull(NeoReadPredicates.resolve(null, NeoExtensionChannel.REST_SINGLE));
      dispatcher.verify(() -> NeoExtensionDispatcher.resolveOnly(any()), never());
    }
  }

  @Test
  @DisplayName("resolve — No customization resolved returns null")
  void resolveNoCustomizationReturnsNull() {
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(null);

      assertNull(NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.REST_SINGLE));
    }
  }

  @Test
  @DisplayName("resolve — A customization that declares no predicate returns null")
  void resolveEmptyPredicatesReturnNull() {
    NeoHandler customization = declaring(Collections.emptyList());
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any()))
          .thenReturn(customization);

      assertNull(NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.REST_SINGLE));
    }
  }

  @Test
  @DisplayName("resolve — A customization that returns a null list returns null")
  void resolveNullPredicateListReturnsNull() {
    NeoHandler customization = declaring(null);
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any()))
          .thenReturn(customization);

      assertNull(NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.MCP));
    }
  }

  @Test
  @DisplayName("resolve — The default NeoHandler#readPredicates declares nothing")
  void resolveDefaultReadPredicatesIsEmpty() {
    NeoHandler plain = new NeoHandler() {
      @Override
      public NeoResponse handle(NeoContext context) {
        return null;
      }

      @Override
      public NeoResponse afterHandle(NeoContext context) {
        return null;
      }
    };
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(plain);

      assertEquals(Collections.emptyList(), plain.readPredicates(context(QUALIFIER)));
      assertNull(NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.REST_SINGLE));
    }
  }

  // ---- resolveFilterAliases (ETP-5705) ----

  /**
   * The aliases come from the same customization the predicates do, and every way of declaring
   * nothing — no customization, the default method, a {@code null} map — reads as an empty map,
   * so the MCP where builder never has to guard against {@code null}.
   */
  @Test
  @DisplayName("resolveFilterAliases — the customization's map, else an empty map")
  void resolveFilterAliasesReturnsTheDeclaredMapOrEmpty() {
    Map<String, String> declared = Map.of("shown", "storedTwin");
    NeoHandler aliasing = mock(NeoHandler.class);
    when(aliasing.filterAliases(any())).thenReturn(declared);
    NeoHandler nullMap = mock(NeoHandler.class);
    when(nullMap.filterAliases(any())).thenReturn(null);
    NeoHandler plain = new NeoHandler() {
      @Override
      public NeoResponse handle(NeoContext context) {
        return null;
      }
    };
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any()))
          .thenReturn(aliasing, nullMap, plain, null);

      assertEquals(declared,
          NeoReadPredicates.resolveFilterAliases(context(QUALIFIER), NeoExtensionChannel.MCP));
      for (int i = 0; i < 3; i++) {
        assertEquals(Collections.emptyMap(),
            NeoReadPredicates.resolveFilterAliases(context(QUALIFIER), NeoExtensionChannel.MCP));
      }
      assertEquals(Collections.emptyMap(),
          NeoReadPredicates.resolveFilterAliases(null, NeoExtensionChannel.MCP));
    }
  }

  @Test
  @DisplayName("resolve — One predicate is returned parenthesised")
  void resolveOnePredicateIsParenthesised() {
    NeoHandler customization = declaring(List.of("e.active = true"));
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any()))
          .thenReturn(customization);

      assertEquals("(e.active = true)",
          NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.REST_SINGLE));
    }
  }

  @Test
  @DisplayName("resolve — Several predicates are parenthesised and joined with and")
  void resolveSeveralPredicatesAreAnded() {
    NeoHandler customization = declaring(List.of("e.a = 1", "e.b = 2 or e.b is null"));
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any()))
          .thenReturn(customization);

      assertEquals("(e.a = 1) and (e.b = 2 or e.b is null)",
          NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.REST_SINGLE));
    }
  }

  @Test
  @DisplayName("resolve — Blank and null entries are skipped")
  void resolveBlankEntriesAreSkipped() {
    NeoHandler customization = declaring(Arrays.asList("", "e.a = 1", "   ", null, "e.b = 2"));
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any()))
          .thenReturn(customization);

      assertEquals("(e.a = 1) and (e.b = 2)",
          NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.REST_SINGLE));
    }
  }

  @Test
  @DisplayName("resolve — Only blank entries return null")
  void resolveOnlyBlankEntriesReturnNull() {
    NeoHandler customization = declaring(Arrays.asList("", "  ", null));
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any()))
          .thenReturn(customization);

      assertNull(NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.REST_SINGLE));
    }
  }

  @Test
  @DisplayName("resolve — An exception thrown by the customization propagates")
  void resolveExceptionPropagates() {
    NeoHandler customization = mock(NeoHandler.class);
    IllegalStateException failure = new IllegalStateException("predicate failure");
    when(customization.readPredicates(any())).thenThrow(failure);
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any()))
          .thenReturn(customization);

      NeoContext ctx = context(QUALIFIER);
      IllegalStateException thrown = assertThrows(IllegalStateException.class,
          () -> NeoReadPredicates.resolve(ctx, NeoExtensionChannel.REST_SINGLE));
      assertSame(failure, thrown);
    }
  }

  @Test
  @DisplayName("resolve — The request carries spec, entity, qualifier, READ surface and channel")
  void resolveRequestCarriesTheReadCoordinates() {
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(null);
      NeoContext ctx = context(QUALIFIER);

      NeoReadPredicates.resolve(ctx, NeoExtensionChannel.MCP);

      ArgumentCaptor<NeoExtensionRequest> captor =
          ArgumentCaptor.forClass(NeoExtensionRequest.class);
      dispatcher.verify(() -> NeoExtensionDispatcher.resolveOnly(captor.capture()));
      NeoExtensionRequest request = captor.getValue();
      assertEquals(QUALIFIER, request.qualifier());
      assertEquals(SPEC, request.specName());
      assertEquals(ENTITY, request.entityName());
      assertEquals(NeoExtensionSurface.READ, request.surface());
      assertEquals(NeoExtensionChannel.MCP, request.channel());
      assertSame(ctx, request.context());
    }
  }

  @Test
  @DisplayName("resolve — A context with no SFEntity resolves with a null qualifier")
  void resolveNoSfEntityMeansNullQualifier() {
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(null);
      NeoContext ctx = NeoContext.builder()
          .specName(SPEC).entityName(ENTITY).httpMethod("GET")
          .endpointType(NeoEndpointType.CRUD).build();

      assertNull(NeoReadPredicates.resolve(ctx, NeoExtensionChannel.REST_SINGLE));

      ArgumentCaptor<NeoExtensionRequest> captor =
          ArgumentCaptor.forClass(NeoExtensionRequest.class);
      dispatcher.verify(() -> NeoExtensionDispatcher.resolveOnly(captor.capture()));
      assertNull(captor.getValue().qualifier());
    }
  }

  // ---- resolve through the real NeoExtensionDispatcher: the qualifier fallback picks the
  // resolver of the channel, the same split every other surface uses ----

  @Test
  @DisplayName("resolve via dispatcher — REST resolves the qualifier through NeoServletSupport.lookupHandler")
  void dispatcherRestUsesServletLookup() {
    NeoHandler customization = declaring(List.of("e.rest = true"));
    try (MockedStatic<NeoExtensionIndex> index = mockStatic(NeoExtensionIndex.class);
         MockedStatic<NeoServletSupport> rest = mockStatic(NeoServletSupport.class);
         MockedStatic<NeoHandlerLookup> mcp = mockStatic(NeoHandlerLookup.class)) {
      index.when(() -> NeoExtensionIndex.resolve(any(), any(), any())).thenReturn(null);
      rest.when(() -> NeoServletSupport.lookupHandler(QUALIFIER)).thenReturn(customization);

      assertEquals("(e.rest = true)",
          NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.REST_SINGLE));
      mcp.verify(() -> NeoHandlerLookup.byQualifier(any()), never());
    }
  }

  @Test
  @DisplayName("resolve via dispatcher — MCP resolves the qualifier through NeoHandlerLookup.byQualifier")
  void dispatcherMcpUsesHandlerLookup() {
    NeoHandler customization = declaring(List.of("e.mcp = true"));
    try (MockedStatic<NeoExtensionIndex> index = mockStatic(NeoExtensionIndex.class);
         MockedStatic<NeoServletSupport> rest = mockStatic(NeoServletSupport.class);
         MockedStatic<NeoHandlerLookup> mcp = mockStatic(NeoHandlerLookup.class)) {
      index.when(() -> NeoExtensionIndex.resolve(any(), any(), any())).thenReturn(null);
      mcp.when(() -> NeoHandlerLookup.byQualifier(QUALIFIER)).thenReturn(customization);

      assertEquals("(e.mcp = true)",
          NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.MCP));
      rest.verify(() -> NeoServletSupport.lookupHandler(any()), never());
    }
  }

  @Test
  @DisplayName("resolve via dispatcher — An @NeoExtension customization wins over the qualifier")
  void dispatcherAnnotationWinsOverQualifier() {
    NeoHandler annotated = declaring(List.of("e.annotated = true"));
    try (MockedStatic<NeoExtensionIndex> index = mockStatic(NeoExtensionIndex.class);
         MockedStatic<NeoServletSupport> rest = mockStatic(NeoServletSupport.class)) {
      index.when(() -> NeoExtensionIndex.resolve(SPEC, ENTITY, QUALIFIER)).thenReturn(annotated);

      assertEquals("(e.annotated = true)",
          NeoReadPredicates.resolve(context(QUALIFIER), NeoExtensionChannel.REST_SINGLE));
      rest.verify(() -> NeoServletSupport.lookupHandler(any()), never());
    }
  }

  @Test
  @DisplayName("resolve via dispatcher — No annotation and a blank qualifier resolves nothing")
  void dispatcherBlankQualifierResolvesNothing() {
    try (MockedStatic<NeoExtensionIndex> index = mockStatic(NeoExtensionIndex.class);
         MockedStatic<NeoServletSupport> rest = mockStatic(NeoServletSupport.class)) {
      index.when(() -> NeoExtensionIndex.resolve(any(), any(), any())).thenReturn(null);

      assertNull(NeoReadPredicates.resolve(context(null), NeoExtensionChannel.REST_SINGLE));
      rest.verify(() -> NeoServletSupport.lookupHandler(any()), never());
    }
  }

  // ---- and ----

  @Test
  @DisplayName("and — Both present are parenthesised and joined")
  void andBothPresent() {
    assertEquals("(e.a = 1) and ((e.b = 2))", NeoReadPredicates.and("e.a = 1", "(e.b = 2)"));
  }

  @Test
  @DisplayName("and — A blank predicate returns the existing clause unchanged")
  void andBlankPredicate() {
    assertEquals("e.a = 1", NeoReadPredicates.and("e.a = 1", "  "));
    assertEquals("e.a = 1", NeoReadPredicates.and("e.a = 1", null));
  }

  @Test
  @DisplayName("and — A blank existing clause returns the predicate alone")
  void andBlankExisting() {
    assertEquals("(e.b = 2)", NeoReadPredicates.and(null, "(e.b = 2)"));
    assertEquals("(e.b = 2)", NeoReadPredicates.and("", "(e.b = 2)"));
  }

  @Test
  @DisplayName("and — Both blank returns the existing value")
  void andBothBlank() {
    assertNull(NeoReadPredicates.and(null, null));
  }

  // ---- forRestListGet ----

  @Test
  @DisplayName("forRestListGet — A non-GET request resolves nothing")
  void forRestListGetNonGetReturnsNull() {
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      SFEntity sfEntity = mock(SFEntity.class);
      when(sfEntity.getJavaQualifier()).thenReturn(QUALIFIER);
      NeoContext ctx = NeoContext.builder()
          .specName(SPEC).entityName(ENTITY).httpMethod("POST")
          .endpointType(NeoEndpointType.CRUD).sfEntity(sfEntity).build();

      assertNull(NeoReadPredicates.forRestListGet(ctx));
      dispatcher.verify(() -> NeoExtensionDispatcher.resolveOnly(any()), never());
    }
  }

  @Test
  @DisplayName("forRestListGet — A GET by path id resolves nothing")
  void forRestListGetReadByPathIdReturnsNull() {
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      NeoContext ctx = NeoContext.builder()
          .specName(SPEC).entityName(ENTITY).httpMethod("GET")
          .endpointType(NeoEndpointType.CRUD).recordId("ABC").build();

      assertNull(NeoReadPredicates.forRestListGet(ctx));
      dispatcher.verify(() -> NeoExtensionDispatcher.resolveOnly(any()), never());
    }
  }

  @Test
  @DisplayName("forRestListGet — A GET by query-string id resolves nothing")
  void forRestListGetReadByQueryIdReturnsNull() {
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      NeoContext ctx = NeoContext.builder()
          .specName(SPEC).entityName(ENTITY).httpMethod("GET")
          .endpointType(NeoEndpointType.CRUD).queryParams(Map.of("id", "ABC")).build();

      assertNull(NeoReadPredicates.forRestListGet(ctx));
      dispatcher.verify(() -> NeoExtensionDispatcher.resolveOnly(any()), never());
    }
  }

  @Test
  @DisplayName("forRestListGet — A list GET resolves on the REST_SINGLE channel")
  void forRestListGetListGetResolves() {
    NeoHandler customization = declaring(List.of("e.active = true"));
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any()))
          .thenReturn(customization);

      assertEquals("(e.active = true)", NeoReadPredicates.forRestListGet(context(QUALIFIER)));

      ArgumentCaptor<NeoExtensionRequest> captor =
          ArgumentCaptor.forClass(NeoExtensionRequest.class);
      dispatcher.verify(() -> NeoExtensionDispatcher.resolveOnly(captor.capture()));
      assertEquals(NeoExtensionChannel.REST_SINGLE, captor.getValue().channel());
    }
  }

  @Test
  @DisplayName("forRestListGet — A list GET with no customization returns null")
  void forRestListGetNoCustomizationReturnsNull() {
    try (MockedStatic<NeoExtensionDispatcher> dispatcher =
             mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(null);

      assertNull(NeoReadPredicates.forRestListGet(context(QUALIFIER)));
    }
  }

  // ---- appendAnd ----

  @Test
  @DisplayName("appendAnd — On an empty builder the predicate is appended parenthesised")
  void appendAndEmptyBuilder() {
    StringBuilder where = new StringBuilder();

    NeoReadPredicates.appendAnd(where, "e.a = 1");

    assertEquals("(e.a = 1)", where.toString());
  }

  @Test
  @DisplayName("appendAnd — On a non-empty builder the predicate is ANDed without re-wrapping")
  void appendAndNonEmptyBuilder() {
    StringBuilder where = new StringBuilder("e.x = 1 or e.y = 2");

    NeoReadPredicates.appendAnd(where, "e.a = 1");

    assertEquals("e.x = 1 or e.y = 2 and (e.a = 1)", where.toString());
  }

  @Test
  @DisplayName("appendAnd — A blank or null predicate leaves the builder untouched")
  void appendAndBlankPredicateIsNoOp() {
    StringBuilder where = new StringBuilder("e.x = 1");

    NeoReadPredicates.appendAnd(where, "  ");
    NeoReadPredicates.appendAnd(where, null);
    NeoReadPredicates.appendAnd(where, "");

    assertEquals("e.x = 1", where.toString());
  }

  // ---- resolveListPage ----

  @Test
  @DisplayName("resolveListPage — The entity's own listPage wins and no contributor is asked")
  void resolveListPageCustomizationWinsOverContributors() {
    NeoListPage own = new NeoListPage(List.of("A"), 1);
    NeoHandler customization = mock(NeoHandler.class);
    when(customization.listPage(any())).thenReturn(own);
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class);
        MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(customization);

      assertSame(own, NeoReadPredicates.resolveListPage(context(QUALIFIER)));

      contributors.verifyNoInteractions();
    }
  }

  @Test
  @DisplayName("resolveListPage — A customization that declines falls through to the contributors with its read predicate")
  void resolveListPageDeclinedFallsThroughToContributors() {
    NeoListPage contributed = new NeoListPage(List.of("B"), 1);
    NeoHandler customization = mock(NeoHandler.class);
    when(customization.listPage(any())).thenReturn(null);
    when(customization.readPredicates(any())).thenReturn(List.of("e.a = 1"));
    NeoContext context = context(QUALIFIER);
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class);
        MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(customization);
      contributors.when(() -> NeoListContributors.listPage(context, "(e.a = 1)")).thenReturn(contributed);

      assertSame(contributed, NeoReadPredicates.resolveListPage(context));
    }
  }

  @Test
  @DisplayName("resolveListPage — A null context or a read by id takes no page")
  void resolveListPageNullContextOrRecordIdIsNull() {
    NeoContext byId = NeoContext.builder().specName(SPEC).entityName(ENTITY).httpMethod("GET")
        .recordId("ID1").build();
    try (MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      assertNull(NeoReadPredicates.resolveListPage(null));
      assertNull(NeoReadPredicates.resolveListPage(byId));

      contributors.verifyNoInteractions();
    }
  }

  // ---- fetchRead ----

  /** Its static initialiser asks Weld for a singleton that only exists in a running Etendo. */
  private static DefaultJsonDataService jsonService() {
    try (MockedStatic<WeldUtils> weld = mockStatic(WeldUtils.class)) {
      return mock(DefaultJsonDataService.class);
    }
  }

  private static NeoHandler listPageThrowing(RuntimeException failure) {
    NeoHandler customization = mock(NeoHandler.class);
    when(customization.listPage(any())).thenThrow(failure);
    return customization;
  }

  @Test
  @DisplayName("fetchRead — A keyed refusal of the list page passes through unchanged")
  void fetchReadRefusalPassesThroughUnchanged() {
    NeoRefusalException refusal = new NeoRefusalException(
        NeoResponse.error(422, "bad page"), "ETGO_BadPage");
    NeoContext context = context(QUALIFIER);
    NeoHandler throwing = listPageThrowing(refusal);
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(throwing);

      NeoRefusalException thrown = assertThrows(NeoRefusalException.class,
          () -> NeoReadPredicates.fetchRead(context, jsonService(), Map.of()));

      assertSame(refusal, thrown);
      assertEquals(422, thrown.getResponse().getHttpStatus());
      assertEquals("ETGO_BadPage", thrown.getMessageKey());
    }
  }

  @Test
  @DisplayName("fetchRead — A plain IllegalArgumentException becomes an unkeyed 400 refusal")
  void fetchReadIllegalArgumentBecomesUnkeyed400() throws Exception {
    NeoContext context = context(QUALIFIER);
    NeoHandler throwing = listPageThrowing(new IllegalArgumentException("bad filter"));
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(throwing);

      NeoRefusalException thrown = assertThrows(NeoRefusalException.class,
          () -> NeoReadPredicates.fetchRead(context, jsonService(), Map.of()));

      assertEquals(400, thrown.getResponse().getHttpStatus());
      assertNull(thrown.getMessageKey());
      assertEquals("bad filter",
          thrown.getResponse().getBody().getJSONObject("error").getString("message"));
    }
  }

  @Test
  @DisplayName("fetchRead — With no custom page core's fetch result is returned as is")
  void fetchReadWithoutCustomPageReturnsCoreFetch() throws Exception {
    NeoHandler customization = mock(NeoHandler.class);
    when(customization.listPage(any())).thenReturn(null);
    DefaultJsonDataService jsonService = jsonService();
    Map<String, String> params = Map.of("_startRow", "0");
    when(jsonService.fetch(params)).thenReturn("{\"response\":{}}");
    NeoContext context = context(QUALIFIER);
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class);
        MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(customization);
      contributors.when(() -> NeoListContributors.listPage(any(), any())).thenReturn(null);

      assertEquals("{\"response\":{}}", NeoReadPredicates.fetchRead(context, jsonService, params));
    }
  }

  // ---- fetchRead: the _summary branch (ETP-6833) ----

  private static NeoListAggregateQuery summaryQuery(MockedStatic<NeoListAggregateQuery> aggregates,
      Map<String, String> params, String answer) throws Exception {
    NeoListAggregateQuery query = mock(NeoListAggregateQuery.class);
    aggregates.when(() -> NeoListAggregateQuery.forParams(eq(params), any())).thenReturn(query);
    when(query.summaryResponse(any())).thenReturn(answer);
    return query;
  }

  @Test
  @DisplayName("fetchRead — A blank _summary goes to core without asking the contributors")
  void fetchReadBlankSummaryGoesToCore() throws Exception {
    DefaultJsonDataService jsonService = jsonService();
    Map<String, String> params = Map.of("_summary", "  ");
    when(jsonService.fetch(params)).thenReturn("core");
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class);
        MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(null);
      contributors.when(() -> NeoListContributors.listPage(any(), any())).thenReturn(null);

      assertEquals("core", NeoReadPredicates.fetchRead(context(QUALIFIER), jsonService, params));

      contributors.verify(() -> NeoListContributors.listNarrowing(any(NeoContext.class)), never());
    }
  }

  @Test
  @DisplayName("fetchRead — A _summary no contributor narrows is core's, unchanged")
  void fetchReadSummaryWithoutNarrowingGoesToCore() throws Exception {
    DefaultJsonDataService jsonService = jsonService();
    Map<String, String> params = Map.of("_summary", "{\"name\":\"count\"}");
    when(jsonService.fetch(params)).thenReturn("core");
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class);
        MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class);
        MockedStatic<NeoListAggregateQuery> aggregates = mockStatic(NeoListAggregateQuery.class)) {
      dispatcher.when(() -> NeoExtensionDispatcher.resolveOnly(any())).thenReturn(null);
      contributors.when(() -> NeoListContributors.listPage(any(), any())).thenReturn(null);
      contributors.when(() -> NeoListContributors.listNarrowing(any(NeoContext.class)))
          .thenReturn(NeoListNarrowing.none());

      assertEquals("core", NeoReadPredicates.fetchRead(context(QUALIFIER), jsonService, params));

      aggregates.verify(() -> NeoListAggregateQuery.forParams(any(), any()), never());
    }
  }

  @Test
  @DisplayName("fetchRead — A _summary a contributor narrows is answered by summaryResponse, not by core")
  void fetchReadSummaryWithNarrowingIsTheNarrowedSummary() throws Exception {
    DefaultJsonDataService jsonService = jsonService();
    Map<String, String> params = Map.of("_summary", "{\"name\":\"count\"}");
    NeoListNarrowing narrowing = NeoListNarrowing.of("exists (x :attrV0)", Map.of("attrV0", "v"));
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class);
        MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class);
        MockedStatic<NeoListAggregateQuery> aggregates = mockStatic(NeoListAggregateQuery.class)) {
      contributors.when(() -> NeoListContributors.listNarrowing(any(NeoContext.class))).thenReturn(narrowing);
      NeoListAggregateQuery query = summaryQuery(aggregates, params, "narrowed");

      assertEquals("narrowed", NeoReadPredicates.fetchRead(context(QUALIFIER), jsonService, params));

      org.mockito.Mockito.verify(query).summaryResponse(narrowing);
      org.mockito.Mockito.verifyNoInteractions(jsonService);
      dispatcher.verifyNoInteractions();
      contributors.verify(() -> NeoListContributors.listPage(any(), any()), never());
    }
  }

  @Test
  @DisplayName("fetchRead — A contributor's refusal of a _summary propagates and nothing is fetched")
  void fetchReadSummaryRefusalPropagates() {
    DefaultJsonDataService jsonService = jsonService();
    NeoRefusalException refusal = new NeoRefusalException(NeoResponse.error(400, "no"), "KEY");
    try (MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      contributors.when(() -> NeoListContributors.listNarrowing(any(NeoContext.class))).thenThrow(refusal);

      NeoRefusalException thrown = assertThrows(NeoRefusalException.class,
          () -> NeoReadPredicates.fetchRead(context(QUALIFIER), jsonService,
              Map.of("_summary", "{\"name\":\"count\"}")));

      assertSame(refusal, thrown);
      org.mockito.Mockito.verifyNoInteractions(jsonService);
    }
  }

  // ---- fetchRead: contributed criteria conditions (ETP-6828) ----

  private static final String LEAF_CRITERIA = "{\"attrFilter\":{\"definitionId\":\"d\"}}";

  /** A list read whose criteria is one served leaf, already rewritten as buildDalParams does. */
  private static Map<String, String> rewrittenParams(NeoContext context) {
    NeoListContributor contributor = mock(NeoListContributor.class);
    when(contributor.criteriaKey()).thenReturn("attrFilter");
    when(contributor.criteriaPredicate(any(), any(), org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(NeoListNarrowing.of("exists (x)", Map.of()));
    Map<String, String> params = new HashMap<>(Map.of("criteria", LEAF_CRITERIA, "_startRow", "0"));
    try (MockedStatic<NeoContributorDiscovery> discovery = mockStatic(NeoContributorDiscovery.class)) {
      discovery.when(() -> NeoContributorDiscovery.instances(NeoListContributor.class))
          .thenReturn(List.of(contributor));
      NeoContributedCriteria.rewrite(context, params);
    }
    return params;
  }

  @Test
  @DisplayName("fetchRead — The rows of a contributed page are re-read by id without the criteria")
  @SuppressWarnings("unchecked")
  void fetchReadRowsOfAContributedPageAreReadWithoutCriteria() throws Exception {
    NeoContext context = context(QUALIFIER);
    Map<String, String> params = rewrittenParams(context);
    String marked = params.get("criteria");
    DefaultJsonDataService jsonService = jsonService();
    when(jsonService.fetch(any())).thenReturn("{\"response\":{\"data\":[{\"id\":\"A\"}]}}");
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class);
        MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class)) {
      contributors.when(() -> NeoListContributors.listPage(any(), any()))
          .thenReturn(new NeoListPage(List.of("A"), 1));

      NeoReadPredicates.fetchRead(context, jsonService, params);
    }
    ArgumentCaptor<Map<String, String>> rows = ArgumentCaptor.forClass(Map.class);
    org.mockito.Mockito.verify(jsonService).fetch(rows.capture());
    org.junit.jupiter.api.Assertions.assertFalse(rows.getValue().containsKey("criteria"));
    assertEquals("e.id in ('A')", rows.getValue().get("whereAndFilterClause"));
    assertEquals(marked, params.get("criteria"), "the caller's params are not modified");
  }

  @Test
  @DisplayName("fetchRead — A contributed condition no page serves is a 400, never core's fetch")
  void fetchReadContributedConditionWithoutAPageIsRefused() {
    NeoContext context = context(QUALIFIER);
    Map<String, String> params = rewrittenParams(context);
    DefaultJsonDataService jsonService = jsonService();
    try (MockedStatic<NeoExtensionDispatcher> dispatcher = mockStatic(NeoExtensionDispatcher.class);
        MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class);
        MockedStatic<NeoMessageText> messages = mockStatic(NeoMessageText.class)) {
      NeoRefusalException thrown = assertThrows(NeoRefusalException.class,
          () -> NeoReadPredicates.fetchRead(context, jsonService, params));

      assertEquals(400, thrown.getResponse().getHttpStatus());
      assertEquals(NeoQueryParamGuard.MSG_REFUSED, thrown.getMessageKey());
      org.mockito.Mockito.verifyNoInteractions(jsonService);
    }
  }

  @Test
  @DisplayName("fetchRead — A _summary with only a contributed condition is answered by summaryResponse")
  void fetchReadSummaryWithOnlyAContributedConditionIsNotCores() throws Exception {
    NeoContext context = context(QUALIFIER);
    Map<String, String> params = rewrittenParams(context);
    params.put("_summary", "{\"name\":\"count\"}");
    DefaultJsonDataService jsonService = jsonService();
    try (MockedStatic<NeoListContributors> contributors = mockStatic(NeoListContributors.class);
        MockedStatic<NeoListAggregateQuery> aggregates = mockStatic(NeoListAggregateQuery.class)) {
      contributors.when(() -> NeoListContributors.listNarrowing(any(NeoContext.class)))
          .thenReturn(NeoListNarrowing.none());
      summaryQuery(aggregates, params, "contributed");

      assertEquals("contributed", NeoReadPredicates.fetchRead(context, jsonService, params));
      org.mockito.Mockito.verifyNoInteractions(jsonService);
    }
  }
}
