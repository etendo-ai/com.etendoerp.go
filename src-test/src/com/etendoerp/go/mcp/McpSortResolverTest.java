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
package com.etendoerp.go.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.Property;
import org.openbravo.dal.core.DalUtil;

import com.etendoerp.go.schemaforge.NeoPropertyPaths;
import com.etendoerp.go.schemaforge.data.SFEntity;

/**
 * An {@code etendo_list} {@code orderBy} is settled against the entity before core reads it: a
 * field that resolves is kept (a DB column is rewritten to its property), one that does not, or
 * that the spec excludes, is refused with 422 carrying the names that can be sorted by.
 *
 * @covers com.etendoerp.go.mcp.McpSortResolver
 */
@DisplayName("McpSortResolver settles an orderBy against the entity")
class McpSortResolverTest {

  private static final String ENTITY_NAME = "order";
  private static final List<String> AVAILABLE = List.of("name", "documentNo");

  private final Entity dalEntity = mock(Entity.class);
  private final SFEntity sfEntity = mock(SFEntity.class);
  private final NeoPropertyPaths paths = mock(NeoPropertyPaths.class);
  private MockedStatic<DalUtil> dalUtil;
  private MockedStatic<McpQuerySupport> querySupport;
  private MockedStatic<McpParentScope> parentScope;
  private final McpParentScope.Scope scope = mock(McpParentScope.Scope.class);

  @BeforeEach
  void setUp() {
    dalUtil = mockStatic(DalUtil.class);
    querySupport = mockStatic(McpQuerySupport.class);
    parentScope = mockStatic(McpParentScope.class);
    parentScope.when(() -> McpParentScope.forEntity(sfEntity)).thenReturn(scope);
    when(scope.getParentField()).thenReturn("parent");
    excluded();
    querySupport.when(() -> McpQuerySupport.availableFilterNames(sfEntity, dalEntity))
        .thenReturn(AVAILABLE);
  }

  @AfterEach
  void tearDown() {
    dalUtil.close();
    querySupport.close();
    parentScope.close();
  }

  private void excluded(String... names) {
    querySupport.when(() -> McpQuerySupport.excludedPropertyNames(sfEntity, dalEntity))
        .thenReturn(Set.of(names));
  }

  /** The entity resolves these names as properties (or paths), as DalUtil would. */
  private void resolvable(String... names) {
    for (String name : names) {
      dalUtil.when(() -> DalUtil.getPropertyFromPath(dalEntity, name))
          .thenReturn(mock(Property.class));
    }
  }

  private String resolve(String orderBy) {
    return McpSortResolver.resolve(orderBy, dalEntity, sfEntity, paths, ENTITY_NAME);
  }

  private McpRoutingException refused(String orderBy) {
    return assertThrows(McpRoutingException.class, () -> resolve(orderBy));
  }

  @Test
  @DisplayName("a property, a dotted path and an identifier are kept as given")
  void keepsPropertiesPathsAndIdentifiers() {
    resolvable("name", "businessPartner.name", "businessPartner$_identifier");

    assertEquals("name", resolve("name"));
    assertEquals("businessPartner.name", resolve("businessPartner.name"));
    assertEquals("businessPartner$_identifier", resolve("businessPartner$_identifier"));
  }

  @Test
  @DisplayName("directions come out as a - prefix, in the order given")
  void normalisesDirections() {
    resolvable("name", "documentNo", "id");

    assertEquals("-name", resolve("-name"));
    assertEquals("-name", resolve("name desc"));
    assertEquals("-name", resolve("name DESC"));
    assertEquals("name", resolve("name asc"));
    assertEquals("name,-documentNo,id", resolve("name, documentNo desc , id asc"));
  }

  @Test
  @DisplayName("a DB column name resolves to its property name")
  void rewritesAColumnToItsProperty() {
    Property property = mock(Property.class);
    when(property.getName()).thenReturn("documentNo");
    when(dalEntity.getPropertyByColumnName("documentno", false)).thenReturn(property);

    assertEquals("-documentNo", resolve("documentno desc"));
  }

  @Test
  @DisplayName("a property-path key is kept")
  void keepsAPropertyPathKey() {
    when(paths.isPathKey("customerName")).thenReturn(true);

    assertEquals("customerName", resolve("customerName"));
  }

  @Test
  @DisplayName("an unknown field is refused with 422 and the names that can be sorted by")
  void refusesAnUnknownField() throws Exception {
    McpRoutingException e = refused("nope");

    assertEquals("orderBy", e.getField());
    assertEquals(McpConstants.STATUS_UNPROCESSABLE, e.toEnvelope().getInt(McpConstants.KEY_STATUS));
    assertEquals("[\"name\",\"documentNo\"]",
        e.toEnvelope().getJSONArray(McpConstants.KEY_AVAILABLE).toString());
    assertEquals(true, e.getMessage().contains("'nope'"));
  }

  @Test
  @DisplayName("an excluded field is refused, as a path root and as a column")
  void refusesAnExcludedField() {
    excluded("secret", "costPrice");
    resolvable("secret", "secret.name");
    Property column = mock(Property.class);
    when(column.getName()).thenReturn("costPrice");
    when(dalEntity.getPropertyByColumnName("cost_price", false)).thenReturn(column);

    assertEquals(true, refused("secret").getMessage().contains("'secret'"));
    refused("-secret.name");
    refused("cost_price");
  }

  @Test
  @DisplayName("the parent-scope field stays sortable although it is excluded")
  void parentFieldStaysSortable() {
    excluded("parent");
    resolvable("parent");

    assertEquals("-parent", resolve("parent desc"));
  }

  @Test
  @DisplayName("one refused token refuses the whole orderBy")
  void oneBadTokenRefusesAll() {
    resolvable("name");

    assertEquals("nope", refusedField("name,nope"));
  }

  @Test
  @DisplayName("blank tokens are skipped, as if absent")
  void skipsBlankTokens() {
    resolvable("name", "searchKey");

    assertEquals("name,-searchKey", resolve("name,,-searchKey"));
    assertEquals("name", resolve(" , name"));
  }

  private String sortBy(String orderBy, Entity entity) {
    querySupport.when(() -> McpQuerySupport.withIdTieBreak(any())).thenCallRealMethod();
    return McpSortResolver.sortByParameter(orderBy, entity, sfEntity, paths, ENTITY_NAME);
  }

  @Test
  @DisplayName("sortByParameter is the resolved order plus the id tie-break")
  void sortByParameterResolvesThenTieBreaks() {
    resolvable("name");

    assertEquals("-name,id", sortBy("name desc", dalEntity));
  }

  @Test
  @DisplayName("sortByParameter keeps the order as given, plus the tie-break, without a DAL entity")
  void sortByParameterWithoutDalEntityDoesNotResolve() {
    assertEquals("nope,id", sortBy("nope", null));
  }

  @Test
  @DisplayName("sortByParameter propagates the 422 for an unknown field")
  void sortByParameterRefusesAnUnknownField() {
    McpRoutingException e = assertThrows(McpRoutingException.class, () -> sortBy("nope", dalEntity));

    assertEquals("orderBy", e.getField());
  }

  private String refusedField(String orderBy) {
    String message = refused(orderBy).getMessage();
    return message.substring(message.indexOf('\'') + 1, message.indexOf('\'', message.indexOf('\'') + 1));
  }
}
