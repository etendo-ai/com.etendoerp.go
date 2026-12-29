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
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

/**
 * How a list narrowing is built and combined. New class: no existing test class covers {@link NeoListNarrowing}
 * (the nearest, {@code NeoListContributorsTest}, tests how contributors are discovered and chained, not the value
 * type they exchange).
 *
 * @covers com.etendoerp.go.schemaforge.NeoListNarrowing
 */
public class NeoListNarrowingTest {

  @Test
  public void aNullBlankOrEmptyPredicateIsNone() {
    assertSame(NeoListNarrowing.none(), NeoListNarrowing.of(null, Map.of("a", 1)));
    assertSame(NeoListNarrowing.none(), NeoListNarrowing.of("", Map.of("a", 1)));
    assertSame(NeoListNarrowing.none(), NeoListNarrowing.of("   ", null));
    assertNull(NeoListNarrowing.none().getPredicate());
    assertTrue(NeoListNarrowing.none().getParams().isEmpty());
  }

  @Test
  public void aNullParameterMapBecomesAnEmptyOne() {
    NeoListNarrowing narrowing = NeoListNarrowing.of("e.x = 1", null);

    assertEquals("e.x = 1", narrowing.getPredicate());
    assertTrue(narrowing.getParams().isEmpty());
  }

  @Test
  public void andWithNoneOrNullReturnsTheOtherSide() {
    NeoListNarrowing real = NeoListNarrowing.of("e.x = :p", Map.of("p", 1));

    assertSame(real, real.and(NeoListNarrowing.none()));
    assertSame(real, real.and(null));
    assertSame(real, NeoListNarrowing.none().and(real));
    assertSame(NeoListNarrowing.none(), NeoListNarrowing.none().and(NeoListNarrowing.none()));
  }

  @Test
  public void twoPredicatesCombineInParenthesesWithTheirParametersMerged() {
    NeoListNarrowing first = NeoListNarrowing.of("e.a = :a", Map.of("a", 1));
    NeoListNarrowing second = NeoListNarrowing.of("e.b = :b or e.c = :c", Map.of("b", 2, "c", 3));

    NeoListNarrowing both = first.and(second);

    assertEquals("(e.a = :a) and (e.b = :b or e.c = :c)", both.getPredicate());
    Map<String, Object> expected = new HashMap<>();
    expected.put("a", 1);
    expected.put("b", 2);
    expected.put("c", 3);
    assertEquals(expected, both.getParams());
  }

  @Test
  public void aDuplicateParameterNameIsRefusedInsteadOfRebound() {
    NeoListNarrowing first = NeoListNarrowing.of("e.a = :p", Map.of("p", 1));
    NeoListNarrowing second = NeoListNarrowing.of("e.b = :p", Map.of("p", 2));

    IllegalStateException e = thrown(IllegalStateException.class, () -> first.and(second));

    assertTrue(e.getMessage().contains("p"));
  }

  @Test
  public void theParametersAreACopyThatCannotBeModified() {
    Map<String, Object> source = new HashMap<>();
    source.put("p", 1);
    NeoListNarrowing narrowing = NeoListNarrowing.of("e.a = :p", source);
    source.put("q", 2);

    assertEquals(Map.of("p", 1), narrowing.getParams());
    thrown(UnsupportedOperationException.class, () -> narrowing.getParams().put("z", 3));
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
