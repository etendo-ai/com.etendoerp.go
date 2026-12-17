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

import javax.enterprise.context.Dependent;

import com.etendoerp.go.schemaforge.NeoContext;
import com.etendoerp.go.schemaforge.NeoListContributor;
import com.etendoerp.go.schemaforge.NeoListPage;
import com.etendoerp.go.schemaforge.NeoResponse;

/**
 * Plugs custom fields into every NEO REST list through the generic {@link NeoListContributor} hook: the
 * attribute filter/sort page ({@link AttributeListQuery}) and the {@code attrGrid=true} payload
 * ({@link AttributeGridPayload}). Both decline at once for a list without attribute parameters. The
 * {@code custom-fields} flag and the parameter checks already ran at the toggle point
 * ({@link CustomFieldsFlag#refusalForListParameters}) before any of this.
 */
@Dependent
public class CustomFieldsListContributor implements NeoListContributor {

  @Override
  public NeoListPage listPage(NeoContext context, String readPredicate) {
    // The read predicate is already in the DAL params the attribute page starts from (core's where clause).
    return AttributeListQuery.page(context);
  }

  @Override
  public NeoResponse enrichList(NeoContext context, NeoResponse response) {
    NeoResponse grid = AttributeGridPayload.requested(context) ? AttributeGridPayload.attach(context, response)
        : response;
    // ETP-6584: the public API's payload; it declines by itself (flag off, another entity, an error response).
    return CustomFieldValuesPayload.attach(context, grid);
  }

  /** ETP-6584: a read by id carries the custom fields of its record when asked with {@code attrValues=true}. */
  @Override
  public NeoResponse enrichRead(NeoContext context, NeoResponse response) {
    return CustomFieldValuesPayload.attach(context, response);
  }
}
