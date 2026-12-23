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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;

/** @covers com.etendoerp.go.inboundmail.InboundMimeMessage */
class InboundMimeMessageTest {

  @Test
  void findsAttachmentPathsIndependentlyOfNamesAndDecodesTheirContent() throws Exception {
    InboundMimeMessage message = parse("""
        From: Supplier <Purchases@EXAMPLE.ORG>
        MIME-Version: 1.0
        Content-Type: multipart/mixed; boundary=outer

        --outer
        Content-Type: text/plain

        Invoice attached.
        --outer
        Content-Type: multipart/mixed; boundary=inner

        --inner
        Content-Type: application/pdf
        Content-Disposition: attachment; filename=invoice.pdf
        Content-Transfer-Encoding: base64

        JVBERi0xLjQ=
        --inner--
        --outer
        Content-Type: text/plain
        Content-Disposition: attachment; filename=invoice.pdf

        Not a PDF.
        --outer--
        """);
    assertEquals("Purchases@example.org", message.sender());
    assertEquals(List.of("1.2.1", "1.3"),
        message.attachments().stream().map(InboundMimeMessage.Attachment::path).toList());
    assertArrayEquals("%PDF-1.4".getBytes(StandardCharsets.US_ASCII),
        message.attachments().get(0).read(64));
    assertEquals(4, message.attachments().get(0).read(3).length);
  }

  @Test
  void readsBase64AcrossBufferBoundariesAndKeepsOneByteToDetectOverflow() throws Exception {
    byte[] content = new byte[45_071];
    for (int i = 0; i < content.length; i++) {
      content[i] = (byte) (i ^ (i >>> 8));
    }
    String encoded = Base64.getMimeEncoder(76, new byte[] {'\n'}).encodeToString(content);
    InboundMimeMessage.Attachment attachment = parse("""
        From: supplier@example.org
        MIME-Version: 1.0
        Content-Type: multipart/mixed; boundary=outer

        --outer
        Content-Type: application/pdf
        Content-Disposition: attachment; filename=invoice.pdf
        Content-Transfer-Encoding: base64

        %s
        --outer--
        """.formatted(encoded)).attachments().get(0);

    assertArrayEquals(content, attachment.read(content.length));
    assertArrayEquals(Arrays.copyOf(content, 8193), attachment.read(8192));
    assertArrayEquals(Arrays.copyOf(content, 16385), attachment.read(16384));
  }

  @Test
  void requiresExactlyOneFromHeaderAndMailbox() {
    assertThrows(InboundMimeMessage.Rejected.class,
        () -> parse("From: first@example.org, second@example.org\n\nBody"));
    assertThrows(InboundMimeMessage.Rejected.class,
        () -> parse("From: first@example.org\nFrom: second@example.org\n\nBody"));
    assertThrows(InboundMimeMessage.Rejected.class,
        () -> parse("Return-Path: <first@example.org>\n\nBody"));
  }

  private static InboundMimeMessage parse(String message) throws Exception {
    return InboundMimeMessage.parse(new ByteArrayInputStream(
        message.replace("\n", "\r\n").getBytes(StandardCharsets.US_ASCII)));
  }
}
