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
 * When the custom fields of a record can be written, by the lock rule its window declares: DOCUMENT ({@code DocStatus}
 * must read draft and a {@code Processed} column must not be Y), PROCESSED ({@code Processed} must not be Y) or NONE
 * (always); a column the rule needs and the table lacks fails closed. The rule names columns, never an entity.
 *
 * @covers com.etendoerp.go.attributes.AttributeTargetResolver
 */
public class AttributeTargetResolverTest {

  private final List<Property> properties = new ArrayList<>();
  private final Entity entity = mock(Entity.class);
  private final BaseOBObject target = mock(BaseOBObject.class);

  public AttributeTargetResolverTest() {
    when(entity.getProperties()).thenReturn(properties);
    when(target.getEntity()).thenReturn(entity);
  }

  private void column(String column, String name, Object value) {
    Property property = mock(Property.class);
    when(property.getColumnName()).thenReturn(column);
    when(property.getName()).thenReturn(name);
    properties.add(property);
    when(target.get(name)).thenReturn(value);
  }

  private static final CustomFieldLock DOCUMENT = CustomFieldLock.DOCUMENT;
  private static final CustomFieldLock PROCESSED = CustomFieldLock.PROCESSED;
  private static final CustomFieldLock NONE = CustomFieldLock.NONE;

  // --- NONE: masters, assets, projects ---------------------------------------------------------------

  @Test
  public void noneIsAlwaysEditableWhateverTheColumnsSay() {
    column("DocStatus", "documentStatus", "CO");
    column("Processed", "processed", "Y");

    assertTrue("a processed asset keeps taking custom fields", AttributeTargetResolver.isEditable(target, NONE));
  }

  @Test
  public void noneIsEditableOnATableWithNeitherColumn() {
    column("Name", "name", "anything");

    assertTrue(AttributeTargetResolver.isEditable(target, NONE));
  }

  // --- DOCUMENT ------------------------------------------------------------------------------------

  @Test
  public void documentWithDocStatusOnlyIsEditableInDraftOnly() {
    column("DocStatus", "documentStatus", "DR");
    assertTrue(AttributeTargetResolver.isEditable(target, DOCUMENT));

    for (String status : new String[] { "CO", "VO", "CL", "IP", "UE", "" }) {
      when(target.get("documentStatus")).thenReturn(status);
      assertFalse(status, AttributeTargetResolver.isEditable(target, DOCUMENT));
    }
  }

  @Test
  public void documentWithANullDocStatusIsNotDraft() {
    column("DocStatus", "documentStatus", null);

    assertFalse(AttributeTargetResolver.isEditable(target, DOCUMENT));
  }

  @Test
  public void documentNeedsBothDraftAndNotProcessedWhenTheTableHasBoth() {
    column("DocStatus", "documentStatus", "DR");
    column("Processed", "processed", Boolean.FALSE);
    assertTrue(AttributeTargetResolver.isEditable(target, DOCUMENT));

    when(target.get("processed")).thenReturn(Boolean.TRUE);
    assertFalse("draft but processed", AttributeTargetResolver.isEditable(target, DOCUMENT));

    when(target.get("documentStatus")).thenReturn("CO");
    assertFalse("completed and processed", AttributeTargetResolver.isEditable(target, DOCUMENT));

    when(target.get("processed")).thenReturn(Boolean.FALSE);
    assertFalse("completed but not processed", AttributeTargetResolver.isEditable(target, DOCUMENT));
  }

  @Test
  public void documentOnATableWithoutDocStatusFailsClosed() {
    column("Processed", "processed", Boolean.FALSE);
    assertFalse("a wrong declaration must not let a write through", AttributeTargetResolver.isEditable(target, DOCUMENT));

    properties.clear();
    column("Name", "name", "anything");
    assertFalse(AttributeTargetResolver.isEditable(target, DOCUMENT));
  }

  // --- PROCESSED -----------------------------------------------------------------------------------

  @Test
  public void processedIsEditableWhileNotProcessed() {
    column("Processed", "processed", Boolean.FALSE);
    assertTrue(AttributeTargetResolver.isEditable(target, PROCESSED));

    when(target.get("processed")).thenReturn(Boolean.TRUE);
    assertFalse(AttributeTargetResolver.isEditable(target, PROCESSED));
  }

  @Test
  public void processedIgnoresDocStatus() {
    column("DocStatus", "documentStatus", "CO");
    column("Processed", "processed", Boolean.FALSE);

    assertTrue("completed but not processed is editable under PROCESSED",
        AttributeTargetResolver.isEditable(target, PROCESSED));
  }

  @Test
  public void processedOnATableWithoutTheColumnFailsClosed() {
    column("DocStatus", "documentStatus", "DR");

    assertFalse(AttributeTargetResolver.isEditable(target, PROCESSED));
  }

  // --- how Processed is read -----------------------------------------------------------------------

  @Test
  public void processedIsReadWhetherTheDalMapsItAsABooleanOrAsYText() {
    column("Processed", "processed", "Y");
    assertFalse(AttributeTargetResolver.isEditable(target, PROCESSED));

    when(target.get("processed")).thenReturn("N");
    assertTrue(AttributeTargetResolver.isEditable(target, PROCESSED));

    when(target.get("processed")).thenReturn(null);
    assertTrue("an unset flag is not processed", AttributeTargetResolver.isEditable(target, PROCESSED));
  }

  @Test
  public void columnNamesAreMatchedIgnoringCase() {
    column("docstatus", "documentStatus", "CO");
    column("PROCESSED", "processed", Boolean.FALSE);

    assertFalse(AttributeTargetResolver.isEditable(target, DOCUMENT));
    assertTrue(AttributeTargetResolver.isEditable(target, PROCESSED));
  }
}
