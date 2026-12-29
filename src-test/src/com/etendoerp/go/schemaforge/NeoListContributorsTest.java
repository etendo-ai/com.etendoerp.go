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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONObject;
import org.junit.Test;
import org.mockito.InOrder;

/**
 * How the CDI-discovered list contributors are combined: the first non-null page wins, every contributor enriches
 * the response in discovery order, a list through {@code enrichList} and a read by id through {@code enrichRead}.
 *
 * @covers com.etendoerp.go.schemaforge.NeoListContributors
 * @covers com.etendoerp.go.schemaforge.NeoListContributor
 * @covers com.etendoerp.go.schemaforge.NeoListNarrowing
 */
public class NeoListContributorsTest {

  private static final NeoContext CONTEXT = NeoContext.builder().specName("sales-order").entityName("header")
      .httpMethod("GET").build();

  private static NeoListContributor pageOf(NeoListPage page) {
    NeoListContributor contributor = mock(NeoListContributor.class);
    when(contributor.listPage(any(), any())).thenReturn(page);
    return contributor;
  }

  @Test
  public void listPageReturnsTheFirstNonNullPageAndStopsThere() {
    NeoListPage first = new NeoListPage(List.of("A"), 1);
    NeoListContributor declines = pageOf(null);
    NeoListContributor takes = pageOf(first);
    NeoListContributor never = pageOf(new NeoListPage(List.of("Z"), 1));

    NeoListPage page = NeoListContributors.listPage(List.of(declines, takes, never), CONTEXT, "e.x = 1");

    assertSame(first, page);
    verify(declines).listPage(CONTEXT, "e.x = 1");
    verify(never, never()).listPage(any(), any());
  }

  @Test
  public void listPageIsNullWhenEveryContributorDeclinesOrThereAreNone() {
    assertNull(NeoListContributors.listPage(List.of(pageOf(null), pageOf(null)), CONTEXT, null));
    assertNull(NeoListContributors.listPage(List.of(), CONTEXT, null));
  }

  @Test
  public void enrichListCallsEveryContributorInOrderChainingTheResponse() {
    NeoResponse original = NeoResponse.error(200, "original");
    NeoResponse afterFirst = NeoResponse.error(200, "first");
    NeoResponse afterSecond = NeoResponse.error(200, "second");
    NeoListContributor first = mock(NeoListContributor.class);
    NeoListContributor second = mock(NeoListContributor.class);
    when(first.enrichList(CONTEXT, original)).thenReturn(afterFirst);
    when(second.enrichList(CONTEXT, afterFirst)).thenReturn(afterSecond);

    NeoResponse result = NeoListContributors.enrichList(List.of(first, second), CONTEXT, original);

    assertSame(afterSecond, result);
    InOrder order = inOrder(first, second);
    order.verify(first).enrichList(CONTEXT, original);
    order.verify(second).enrichList(CONTEXT, afterFirst);
  }

  @Test
  public void enrichListWithoutContributorsReturnsTheResponseUnchanged() {
    NeoResponse original = NeoResponse.error(200, "original");

    assertSame(original, NeoListContributors.enrichList(List.of(), CONTEXT, original));
    assertNull(NeoListContributors.enrichList(List.of(), CONTEXT, null));
  }

  @Test
  public void enrichReadCallsEveryContributorInOrderChainingTheResponse() {
    NeoResponse original = NeoResponse.error(200, "original");
    NeoResponse afterFirst = NeoResponse.error(200, "first");
    NeoResponse afterSecond = NeoResponse.error(200, "second");
    NeoListContributor first = mock(NeoListContributor.class);
    NeoListContributor second = mock(NeoListContributor.class);
    when(first.enrichRead(CONTEXT, original)).thenReturn(afterFirst);
    when(second.enrichRead(CONTEXT, afterFirst)).thenReturn(afterSecond);

    NeoResponse result = NeoListContributors.enrichRead(List.of(first, second), CONTEXT, original);

    assertSame(afterSecond, result);
    InOrder order = inOrder(first, second);
    order.verify(first).enrichRead(CONTEXT, original);
    order.verify(second).enrichRead(CONTEXT, afterFirst);
    verify(first, never()).enrichList(any(), any());
  }

  @Test
  public void enrichReadWithoutContributorsReturnsTheResponseUnchanged() {
    NeoResponse original = NeoResponse.error(200, "original");

    assertSame(original, NeoListContributors.enrichRead(List.of(), CONTEXT, original));
  }

  @Test
  public void theDefaultMethodsDeclineAndLeaveTheResponseUntouched() {
    NeoListContributor plain = new NeoListContributor() { };
    NeoResponse original = NeoResponse.error(200, "original");

    assertNull(plain.listPage(CONTEXT, null));
    assertSame(original, plain.enrichList(CONTEXT, original));
    assertSame(original, plain.enrichRead(CONTEXT, original));
  }

  @Test
  public void listNarrowingWithoutContributorsIsNone() {
    NeoListNarrowing narrowing = NeoListContributors.listNarrowing(List.of(), CONTEXT);

    assertSame(NeoListNarrowing.none(), narrowing);
  }

  @Test
  public void listNarrowingOfOneContributorIsItsOwn() {
    NeoListNarrowing own = NeoListNarrowing.of("e.a = :a", Map.of("a", 1));
    NeoListContributor contributor = mock(NeoListContributor.class);
    when(contributor.listNarrowing(CONTEXT)).thenReturn(own);

    NeoListNarrowing narrowing = NeoListContributors.listNarrowing(List.of(contributor), CONTEXT);

    assertSame(own, narrowing);
  }

  @Test
  public void listNarrowingOfTwoContributorsIsTheirAnd() {
    NeoListContributor first = mock(NeoListContributor.class);
    NeoListContributor second = mock(NeoListContributor.class);
    NeoListContributor declines = new NeoListContributor() { };
    when(first.listNarrowing(CONTEXT)).thenReturn(NeoListNarrowing.of("e.a = :a", Map.of("a", 1)));
    when(second.listNarrowing(CONTEXT)).thenReturn(NeoListNarrowing.of("e.b = :b", Map.of("b", 2)));

    NeoListNarrowing narrowing = NeoListContributors.listNarrowing(List.of(first, declines, second), CONTEXT);

    assertEquals("(e.a = :a) and (e.b = :b)", narrowing.getPredicate());
    assertEquals(Map.of("a", 1, "b", 2), narrowing.getParams());
  }

  @Test
  public void aContributorRefusalPropagatesFromListNarrowing() {
    NeoResponse refusal = NeoResponse.error(400, "no");
    NeoListContributor refuses = mock(NeoListContributor.class);
    when(refuses.listNarrowing(CONTEXT)).thenThrow(new NeoRefusalException(refusal, "KEY"));

    NeoRefusalException thrown = thrown(NeoRefusalException.class,
        () -> NeoListContributors.listNarrowing(List.of(refuses), CONTEXT));

    assertSame(refusal, thrown.getResponse());
  }

  @Test
  public void aRefusalAfterAnEarlierNarrowingStillPropagatesAndNoPartialNarrowingIsReturned() {
    NeoListContributor narrows = mock(NeoListContributor.class);
    NeoListContributor refuses = mock(NeoListContributor.class);
    NeoResponse refusal = NeoResponse.error(400, "no");
    when(narrows.listNarrowing(CONTEXT)).thenReturn(NeoListNarrowing.of("e.a = :a", Map.of("a", 1)));
    when(refuses.listNarrowing(CONTEXT)).thenThrow(new NeoRefusalException(refusal, "KEY"));

    NeoRefusalException thrown = thrown(NeoRefusalException.class,
        () -> NeoListContributors.listNarrowing(List.of(narrows, refuses), CONTEXT));

    assertSame(refusal, thrown.getResponse());
  }

  @Test
  public void twoContributorsBindingTheSameParameterNameFailInsteadOfRebindingOne() {
    NeoListContributor first = mock(NeoListContributor.class);
    NeoListContributor second = mock(NeoListContributor.class);
    when(first.listNarrowing(CONTEXT)).thenReturn(NeoListNarrowing.of("e.a = :p", Map.of("p", 1)));
    when(second.listNarrowing(CONTEXT)).thenReturn(NeoListNarrowing.of("e.b = :p", Map.of("p", 2)));

    thrown(IllegalStateException.class,
        () -> NeoListContributors.listNarrowing(List.of(first, second), CONTEXT));
  }

  @Test
  public void theDefaultListNarrowingIsNone() {
    assertSame(NeoListNarrowing.none(), new NeoListContributor() { }.listNarrowing(CONTEXT));
  }

  @Test
  public void byDefaultAContributorServesNoCriteriaConditions() {
    NeoListContributor plain = new NeoListContributor() { };

    assertNull(plain.criteriaKey());
    thrown(UnsupportedOperationException.class, () -> plain.criteriaPredicate(CONTEXT, new JSONObject(), 0));
  }

  private static <T extends Throwable> T thrown(Class<T> type, Runnable action) {
    try {
      action.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        return type.cast(t);
      }
      throw new AssertionError("Unexpected " + t, t);
    }
    throw new AssertionError("Expected " + type.getSimpleName());
  }
}
