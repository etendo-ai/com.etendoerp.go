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

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Set;

import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

/** Organization-scoped entry point for the Platform invoice mail consumer. */
public final class InvoiceInboxEmailIntake {
  private InvoiceInboxEmailIntake() {
  }

  public record Outcome(String fileName, String incomingDocumentId, String rejectionCode) {
  }

  public static int maxAttachmentBytes() {
    return Math.toIntExact(NeoAttachmentPolicy.MAX_FILE_BYTES);
  }

  /** The same sanitized name is used to validate, persist and report the file. */
  public static String attachmentName(String name) {
    return InvoiceInboxIntake.cleanFileName(name);
  }

  public static boolean supports(String name) {
    return InvoiceInboxIntake.SUPPORTED_EXTENSIONS.contains(
        NeoAttachmentPolicy.extensionOf(attachmentName(name)));
  }

  /** Must start with no open application transaction. */
  public static Outcome accept(String clientId, String orgId, String userId, String environment,
      String messageId, String mimePath, String sender, String fileName, byte[] bytes) {
    try {
      OBContext.setOBContext("0", "0", "0", "0");
      String role = new InvoiceInboxWorkStore().roleFor(userId, clientId);
      if (role == null) {
        throw new IllegalStateException("Technical mail identity has no usable role");
      }
      OBContext.setOBContext(userId, role, clientId, orgId);
      OBContext context = OBContext.getOBContext();
      if (!role.equals(context.getRole().getId()) || !userId.equals(context.getUser().getId())
          || !supportsMailScope(context, orgId)) {
        throw new IllegalStateException("Technical mail identity is outside the organization scope");
      }

      OBContext.setAdminMode(true);
      try {
        InvoiceInboxIntake.Result result = InvoiceInboxIntake.ingestEmail(
            () -> new ByteArrayInputStream(bytes), bytes.length, fileName, clientId, orgId,
            new InvoiceInboxIntake.EmailDelivery(environment, messageId, mimePath, sender));
        if (result.isAccepted()) {
          InvoiceInboxProcessor.submit(result.getIncomingDocumentId());
        }
        return new Outcome(result.getFileName(), result.getIncomingDocumentId(), result.getCode());
      } finally {
        OBContext.restorePreviousMode();
      }
    } finally {
      OBDal.getInstance().rollbackAndClose();
      OBContext.setOBContext((OBContext) null);
    }
  }

  static boolean supportsMailScope(OBContext context, String orgId) {
    Set<String> scope = Set.of("0", orgId);
    return InvoiceInboxUploadEndpoint.isWritableOrganization(context, orgId)
        && Arrays.stream(context.getReadableOrganizations()).allMatch(scope::contains);
  }
}
