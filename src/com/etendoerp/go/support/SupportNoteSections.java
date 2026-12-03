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
package com.etendoerp.go.support;

import java.util.ArrayList;
import java.util.List;

import org.codehaus.jettison.json.JSONObject;

/** Sections of the internal Jira note built from the app context sent by the application. */
final class SupportNoteSections {

  private SupportNoteSections() {
  }

  /** Adds the open-record line of the internal note, when the app sent one. */
  static void appendRecord(List<String> lines, JSONObject rec) {
    if (rec == null) {
      return;
    }
    StringBuilder d = new StringBuilder();
    for (String f : new String[] { "type", "identifier" }) {
      if (rec.has(f)) {
        d.append(d.length() > 0 ? " " : "").append(rec.optString(f));
      }
    }
    if (rec.has("status")) {
      d.append(" (estado: ").append(rec.optString("status")).append(')');
    }
    lines.add("**Registro abierto:** " + d);
  }

  /** Adds the account line of the internal note, when the app sent one. */
  static void appendAccount(List<String> lines, JSONObject acc) {
    if (acc == null || acc.length() == 0) {
      return;
    }
    List<String> parts = new ArrayList<>();
    java.util.Iterator<?> it = acc.keys();
    while (it.hasNext()) {
      String k = String.valueOf(it.next());
      parts.add(k + ": " + acc.optString(k));
    }
    lines.add("**Cuenta:** " + String.join(", ", parts));
  }
}
