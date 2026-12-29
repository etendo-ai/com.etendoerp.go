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
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;

/** Organization-scoped entry point for the Platform invoice mail consumer. */
public final class InvoiceInboxEmailIntake {
  private InvoiceInboxEmailIntake() {
  }

  /** Result of the shared intake, with a document ID on success or a rejection reason. */
  public record Outcome(String fileName, String incomingDocumentId, String rejectionCode) {
  }

  /**
   * Returns the same decoded attachment limit used by the manual upload.
   *
   * @return maximum allowed bytes
   */
  public static int maxAttachmentBytes() {
    return Math.toIntExact(NeoAttachmentPolicy.MAX_FILE_BYTES);
  }

  /**
   * Sanitizes the filename used to validate, persist and report the file.
   *
   * @param name submitted filename
   * @return filename normalized by Invoice Inbox intake
   */
  public static String attachmentName(String name) {
    return InvoiceInboxIntake.cleanFileName(name);
  }

  /**
   * Determines whether the filename is eligible for Invoice Inbox intake.
   *
   * @param name submitted filename
   * @return whether the sanitized extension is supported
   */
  public static boolean supports(String name) {
    return InvoiceInboxIntake.SUPPORTED_EXTENSIONS.contains(
        NeoAttachmentPolicy.extensionOf(attachmentName(name)));
  }

  /** The resolved organization, worker identity and receipt needed to deduplicate a MIME part. */
  public record DeliveryContext(String clientId, String orgId, String userId, String environment,
                                String messageId, String mimePath, String sender) {
  }

  /**
   * Commits an email attachment through the shared intake, starting with no open transaction.
   *
   * @param delivery resolved delivery scope and idempotency metadata
   * @param fileName submitted filename
   * @param bytes decoded attachment
   * @return committed document or attachment rejection
   * @throws IOException if the attachment stream cannot be closed
   */
  public static Outcome accept(DeliveryContext delivery, String fileName, byte[] bytes)
      throws IOException {
    String userId = delivery.userId();
    String clientId = delivery.clientId();
    String orgId = delivery.orgId();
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
      try (var stream = new ByteArrayInputStream(bytes)) {
        InvoiceInboxIntake.Result result = InvoiceInboxIntake.ingestEmail(
            () -> stream, bytes.length, fileName, clientId, orgId,
            new InvoiceInboxIntake.EmailDelivery(delivery.environment(), delivery.messageId(),
                delivery.mimePath(), delivery.sender()));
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
    if ("0".equals(orgId) || !context.getWritableOrganizations().equals(Set.of(orgId))) {
      return false;
    }
    Set<String> scope = new HashSet<>(
        context.getOrganizationStructureProvider().getNaturalTree(orgId));
    scope.add("0");
    return Arrays.stream(context.getReadableOrganizations()).allMatch(scope::contains);
  }
}
