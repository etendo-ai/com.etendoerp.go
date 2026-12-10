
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
