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


package com.etendoerp.go.inboundmail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.codehaus.jettison.json.JSONException;
import org.junit.jupiter.api.Test;

/** @covers com.etendoerp.go.inboundmail.SesReceipt */
class SesReceiptTest {

  @Test
  void routesUsingEnvelopeEvenWhenMimeDestinationDiffers() throws JSONException {
    SesReceipt receipt = parse("PASS", "PASS", "sender@example.org");
    assertEquals(List.of("bcc@inbound.example.org"), receipt.recipients());
    assertEquals(SesReceipt.Verdict.ACCEPTED, receipt.verdict());
  }

  @Test
  void resolvesTheConfiguredPrefixWhenSesReportsOnlyTheMessageId() throws JSONException {
    String body = notification("PASS", "PASS", "sender@example.org")
        .replace("mail/ses-id", "ses-id");
    assertEquals("mail/ses-id", SesReceipt.parse(body, "inbound-bucket", "mail/").objectKey());
  }

  @Test
  void rejectsFailedAuthenticationAndContentScans() throws JSONException {
    assertEquals(SesReceipt.Verdict.REJECTED_AUTHENTICATION,
        parse("FAIL", "PASS", "sender@example.org").verdict());
    assertEquals(SesReceipt.Verdict.REJECTED_CONTENT,
        parse("PASS", "FAIL", "sender@example.org").verdict());
    assertEquals(SesReceipt.Verdict.INDETERMINATE,
        parse("PASS", "GRAY", "sender@example.org").verdict());
  }

  @Test
  void grayRequiresEvidenceOfAlignedSpf() throws JSONException {
    assertEquals(SesReceipt.Verdict.ACCEPTED,
        parse("GRAY", "PASS", "sender@example.org").verdict());
    assertEquals(SesReceipt.Verdict.INDETERMINATE,
        parse("GRAY", "PASS", "forwarder@example.net").verdict());
  }

  @Test
  void rejectsObjectsOutsideTheConfiguredLocation() {
    assertThrows(JSONException.class,
        () -> SesReceipt.parse(notification("PASS", "PASS", "sender@example.org"),
            "different-bucket", "mail/"));
    assertThrows(JSONException.class,
        () -> SesReceipt.parse(notification("PASS", "PASS", "sender@example.org"),
            "inbound-bucket", "different-prefix/"));
  }

  private static SesReceipt parse(String dmarc, String virus, String source) throws JSONException {
    return SesReceipt.parse(notification(dmarc, virus, source), "inbound-bucket", "mail/");
  }

  private static String notification(String dmarc, String virus, String source) {
    return """
        {
          "notificationType": "Received",
          "mail": {
            "messageId": "ses-id", "headersTruncated": false, "source": "%s",
            "destination": ["visible@example.net"],
            "commonHeaders": { "from": ["Supplier <supplier@example.org>"] }
          },
          "receipt": {
            "recipients": ["BCC@inbound.example.org"],
            "dmarcVerdict": { "status": "%s" },
            "spfVerdict": { "status": "PASS" },
            "spamVerdict": { "status": "PASS" },
            "virusVerdict": { "status": "%s" },
            "action": { "type": "S3", "bucketName": "inbound-bucket", "objectKey": "mail/ses-id" }
          }
        }
        """.formatted(source, dmarc, virus);
  }
}
