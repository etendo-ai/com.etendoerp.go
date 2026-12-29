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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.mail.MessagingException;
import javax.mail.Multipart;
import javax.mail.Part;
import javax.mail.internet.AddressException;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeMessage;

/** A bounded original with one author mailbox and stable paths for its attachment candidates. */
final class InboundMimeMessage {
  static final int MAX_ORIGINAL_BYTES = 30 * 1024 * 1024;
  private static final int MAX_MIME_DEPTH = 12;
  private static final int MAX_MIME_PARTS = 200;
  private static final String INVALID_SENDER = "invalid_sender";

  record Attachment(String path, String name, Part part) {
    byte[] read(int limit) throws IOException, MessagingException {
      try (InputStream stream = part.getInputStream()) {
        // JavaMail's Base64 decoder reports EOF on the zero-length reads made by readNBytes(int).
        byte[] buffer = new byte[8192];
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        int remaining = limit + 1;
        while (remaining > 0) {
          int count = stream.read(buffer, 0, Math.min(remaining, buffer.length));
          if (count == -1) {
            break;
          }
          decoded.write(buffer, 0, count);
          remaining -= count;
        }
        return decoded.toByteArray();
      }
    }
  }

  /** A permanent input problem. Network and storage IO failures remain retryable. */
  static final class Rejected extends Exception {
    Rejected(String code) {
      super(code);
    }
  }

  private final String sender;
  private final List<Attachment> attachments = new ArrayList<>();
  private int partsSeen;

  private InboundMimeMessage(String sender) {
    this.sender = sender;
  }

  static InboundMimeMessage parse(InputStream original)
      throws IOException, MessagingException, Rejected {
    byte[] bytes = original.readNBytes(MAX_ORIGINAL_BYTES + 1);
    if (bytes.length > MAX_ORIGINAL_BYTES) {
      throw new Rejected("message_too_large");
    }
    MimeMessage message = new MimeMessage(null, new ByteArrayInputStream(bytes));
    String[] from = message.getHeader("From");
    if (from == null || from.length != 1) {
      throw new Rejected(INVALID_SENDER);
    }
    InboundMimeMessage parsed = new InboundMimeMessage(mailbox(from[0]));
    parsed.walk(message, "1", 0);
    return parsed;
  }

  static String mailbox(String value) throws Rejected {
    try {
      InternetAddress[] addresses = InternetAddress.parse(value, true);
      if (addresses.length != 1 || addresses[0].isGroup()) {
        throw new Rejected(INVALID_SENDER);
      }
      addresses[0].validate();
      String address = addresses[0].getAddress();
      int domainAt = address.lastIndexOf('@');
      if (domainAt < 1 || address.length() > 255) {
        throw new Rejected(INVALID_SENDER);
      }
      return address.substring(0, domainAt + 1)
          + address.substring(domainAt + 1).toLowerCase(Locale.ROOT);
    } catch (AddressException e) {
      throw new Rejected(INVALID_SENDER);
    }
  }

  private void walk(Part part, String path, int depth)
      throws IOException, MessagingException, Rejected {
    if (++partsSeen > MAX_MIME_PARTS || depth > MAX_MIME_DEPTH) {
      throw new Rejected("mime_structure_limit");
    }
    String name = part.getFileName();
    if (name != null || Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())) {
      attachments.add(new Attachment(path, name == null ? "attachment" : name, part));
    } else if (part.isMimeType("multipart/*")) {
      Multipart multipart = (Multipart) part.getContent();
      for (int i = 0; i < multipart.getCount(); i++) {
        walk(multipart.getBodyPart(i), path + "." + (i + 1), depth + 1);
      }
    }
  }

  String sender() {
    return sender;
  }

  List<Attachment> attachments() {
    return List.copyOf(attachments);
  }
}
