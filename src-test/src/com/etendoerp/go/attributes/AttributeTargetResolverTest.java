/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance with
 * the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
    // ... 348 lines omitted
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
// ... 341 more lines (total: 356)

package com.etendoerp.go.attributes;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;
import org.openbravo.base.model.Entity;
import org.openbravo.base.model.Property;
import org.openbravo.base.structure.BaseOBObject;

/**
 * When the custom fields of a record can be written: decided by the table's structure (a {@code DocStatus} column
 * must read draft, a {@code Processed} column must not be processed), never by naming an entity.
 *
 * @covers com.etendoerp.go.attributes.AttributeTargetResolver
 */
public class AttributeTargetResolverTest {

  private final List<Property> properties = new ArrayList<>();
  private final Entity entity = mock(Entity.class);
  private final BaseOBObject record = mock(BaseOBObject.class);

  public AttributeTargetResolverTest() {
    when(entity.getProperties()).thenReturn(properties);
    when(record.getEntity()).thenReturn(entity);
  }

  private void column(String column, String name, Object value) {
    Property property = mock(Property.class);
    when(property.getColumnName()).thenReturn(column);
    when(property.getName()).thenReturn(name);
    properties.add(property);
    when(record.get(name)).thenReturn(value);
  }

  @Test
  public void aTableWithNeitherColumnIsAlwaysEditable() {
    column("Name", "name", "anything");

    assertTrue(AttributeTargetResolver.isEditable(record));
  }

  @Test
  public void docStatusOnlyIsEditableInDraftOnly() {
    column("DocStatus", "documentStatus", "DR");
    assertTrue(AttributeTargetResolver.isEditable(record));

    for (String status : new String[] { "CO", "VO", "CL", "IP", "UE", "" }) {
      when(record.get("documentStatus")).thenReturn(status);
      assertFalse(status, AttributeTargetResolver.isEditable(record));
    }
  }

  @Test
  public void aNullDocStatusIsNotDraft() {
    column("DocStatus", "documentStatus", null);

    assertFalse(AttributeTargetResolver.isEditable(record));
  }

  @Test
  public void processedOnlyIsEditableWhileNotProcessed() {
    column("Processed", "processed", Boolean.FALSE);
    assertTrue(AttributeTargetResolver.isEditable(record));

    when(record.get("processed")).thenReturn(Boolean.TRUE);
    assertFalse(AttributeTargetResolver.isEditable(record));
  }

  @Test
  public void processedIsReadWhetherTheDalMapsItAsABooleanOrAsYText() {
    column("Processed", "processed", "Y");
    assertFalse(AttributeTargetResolver.isEditable(record));

    when(record.get("processed")).thenReturn("N");
    assertTrue(AttributeTargetResolver.isEditable(record));

    when(record.get("processed")).thenReturn(null);
    assertTrue(AttributeTargetResolver.isEditable(record));
  }

  @Test
  public void aDocumentNeedsBothDraftAndNotProcessed() {
    column("DocStatus", "documentStatus", "DR");
    column("Processed", "processed", Boolean.FALSE);
    assertTrue(AttributeTargetResolver.isEditable(record));

    when(record.get("processed")).thenReturn(Boolean.TRUE);
    assertFalse("draft but processed", AttributeTargetResolver.isEditable(record));

    when(record.get("documentStatus")).thenReturn("CO");
    assertFalse("completed and processed", AttributeTargetResolver.isEditable(record));

    when(record.get("processed")).thenReturn(Boolean.FALSE);
    assertFalse("completed but not processed", AttributeTargetResolver.isEditable(record));
  }

  @Test
  public void columnNamesAreMatchedIgnoringCase() {
    column("docstatus", "documentStatus", "CO");

    assertFalse(AttributeTargetResolver.isEditable(record));
  }
}

