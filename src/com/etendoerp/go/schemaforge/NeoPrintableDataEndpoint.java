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

package com.etendoerp.go.schemaforge;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.servlet.http.HttpServletRequest;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.weld.WeldUtils;

import com.etendoerp.go.schemaforge.data.SFEntity;
import com.etendoerp.go.schemaforge.data.SFSpec;

/**
 * Read-only data for one authenticated printable. NEO authenticates the caller first.
 * The server's builder and the active root entity must agree on the document.
 * A draft can be previewed without attachment write access or a stored PDF.
 */
final class NeoPrintableDataEndpoint {
  private static final Logger log = LogManager.getLogger(NeoPrintableDataEndpoint.class);
  private static final Pattern PATH = Pattern.compile("/printable-data/([a-z][a-z0-9-]{0,63})/([a-zA-Z0-9]{1,32})");
  private static final String SHOW_EXCHANGE_RATE = "showExchangeRate=true";

  private NeoPrintableDataEndpoint() {
  }

  static NeoResponse handle(NeoServlet servlet, String method, HttpServletRequest request) {
    if (!"GET".equals(method)) {
      return NeoResponse.error(405, "Printable data only supports GET");
    }
    if (!NeoAttachmentTarget.hasPrintableCaller()) {
      return NeoResponse.error(401, "Authentication required");
    }
    Matcher match = PATH.matcher(request.getPathInfo());
    String query = request.getQueryString();
    if (!match.matches() || (query != null && !SHOW_EXCHANGE_RATE.equals(query))
        || request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null) {
      return NeoResponse.error(400, "Invalid printable request");
    }
    String name = match.group(1);
    NeoPrintableDataBuilder builder = NeoPrintableDataBuilder.find(name,
        WeldUtils.getInstances(NeoPrintableDataBuilder.class));
    SFSpec spec = builder == null ? null : NeoServletSupport.findSpec(name);
    if (spec == null || !name.equals(spec.getName())) {
      return unavailable();
    }
    SFEntity entity = servlet.findEntity(spec.getId(), builder.headerEntity());
    return read(spec, entity, builder, match.group(2), query != null);
  }

  private static NeoResponse read(SFSpec spec, SFEntity entity, NeoPrintableDataBuilder builder,
      String recordId, boolean showExchangeRate) {
    if (entity == null
        || !builder.headerEntity().equals(entity.getName())
        || !spec.getName().equals(NeoPdfSourceConfig.printDocumentOf(entity))) {
      return unavailable();
    }
    if (showExchangeRate && !(builder instanceof NeoPrintableDataBuilder.WithExchangeRate)) {
      return NeoResponse.error(400, "Exchange rate display is unavailable for this document");
    }
    try {
      NeoAttachmentTarget.resolve(spec, entity, recordId, false);
      JSONObject data = showExchangeRate
          ? ((NeoPrintableDataBuilder.WithExchangeRate) builder).build(recordId, true)
          : builder.build(recordId);
      return NeoResponse.ok(new JSONObject().put("document", spec.getName()).put("data", data));
    } catch (NeoAttachmentTarget.Refused refusal) {
      return refusal.getStatus() == 403
          ? NeoResponse.error(403, NeoAttachmentAuthorizer.ACCESS_DENIED) : unavailable();
    } catch (NeoPrintableDataBuilder.PrintableDataException | JSONException error) {
      log.warn("Printable data unavailable: {}", error.getClass().getSimpleName());
      return unavailable();
    }
  }

  private static NeoResponse unavailable() {
    return NeoResponse.error(404, "Printable document not found");
  }
}
