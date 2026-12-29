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
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

/**
 * The files the user attached in the Copilot chat that go to the support ticket (Epic ETP-3504, fusion
 * Copilot + ValerIA, phase F4). Pure: it only validates and decodes the request's attachments; the
 * upload itself is {@link SupportJiraEscalation#uploadAttachments}. The same validated files are also kept in
 * Etendo as attachments of the case ({@link SupportAttachmentStore}).
 *
 * <p>Wire format (the one {@code SupportConversationsServlet#handleSendMessage} already accepts):
 * {@code [{name, mimeType, data}]} with {@code data} the file in base64. Limits and types as ValerIA's
 * ({@code callbacks._extract_inline_files}): at most {@link #MAX_FILES} files of {@link #MAX_BYTES} each;
 * images, PDF, Word, Excel, CSV, plain text and Markdown. Anything else is skipped with a log, never
 * an error: the ticket matters more than one attachment. {@code image/svg+xml} is skipped too (it is an
 * image that can carry script).
 */
final class SupportJiraAttachments {

  private static final Logger log = LogManager.getLogger(SupportJiraAttachments.class);

  /** Most files uploaded for one escalation or one message. */
  static final int MAX_FILES = 10;
  /** Largest file uploaded, in bytes once decoded. */
  static final int MAX_BYTES = 10 * 1024 * 1024;

  static final String MIME_PDF = "application/pdf";
  static final String MIME_DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
  static final String MIME_XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
  static final String MIME_CSV = "text/csv";
  static final String MIME_TXT = "text/plain";
  static final String MIME_MD = "text/markdown";
  static final String MIME_OCTET = "application/octet-stream";
  private static final String MIME_SVG = "image/svg+xml";
  private static final String FIELD_NAME = "name";
  private static final String FIELD_MIME = "mimeType";
  private static final String FIELD_DATA = "data";

  /** Mime type by file extension: for the files a browser sends without a type (or as octet-stream). */
  private static final Map<String, String> MIME_BY_EXTENSION = Map.ofEntries(
      Map.entry("pdf", MIME_PDF), Map.entry("docx", MIME_DOCX), Map.entry("xlsx", MIME_XLSX),
      Map.entry("csv", MIME_CSV), Map.entry("txt", MIME_TXT), Map.entry("md", MIME_MD),
      Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
      Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"));

  private SupportJiraAttachments() {
  }

  /** One validated file, ready to upload. */
  static final class FileToUpload {
    final String name;
    final String mimeType;
    final byte[] bytes;

    FileToUpload(String name, String mimeType, byte[] bytes) {
      this.name = name;
      this.mimeType = mimeType;
      this.bytes = bytes;
    }
  }

  /** The type to upload the file as, or {@code null} when its type is not allowed. */
  static String allowedMimeType(String mimeType, String name) {
    String mime = mimeType == null ? "" : mimeType.trim().toLowerCase(Locale.ROOT);
    int semicolon = mime.indexOf(';');
    if (semicolon >= 0) {
      mime = mime.substring(0, semicolon).trim();
    }
    if (mime.isEmpty() || MIME_OCTET.equals(mime)) {
      mime = MIME_BY_EXTENSION.getOrDefault(extension(name), "");
    }
    if (mime.startsWith("image/")) {
      return MIME_SVG.equals(mime) ? null : mime;
    }
    boolean document = MIME_PDF.equals(mime) || MIME_DOCX.equals(mime) || MIME_XLSX.equals(mime)
        || MIME_CSV.equals(mime) || MIME_TXT.equals(mime) || MIME_MD.equals(mime);
    return document ? mime : null;
  }

  private static String extension(String name) {
    if (name == null) {
      return "";
    }
    int dot = name.lastIndexOf('.');
    return dot < 0 ? "" : name.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
  }

  /** A file name that is safe as a header value and as a Jira attachment name: no path, no control characters. */
  static String cleanName(String raw, int position) {
    String name = raw == null ? "" : raw;
    name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
    name = name.replaceAll("[\\p{Cntrl}\"]", "_").trim();
    if (name.length() > 120) {
      String ext = extension(name);
      String suffix = ext.isEmpty() || ext.length() > 10 ? "" : "." + ext;
      name = name.substring(0, 120 - suffix.length()) + suffix;
    }
    return name.isEmpty() ? "archivo_" + (position + 1) : name;
  }

  /**
   * The valid files among the request's attachments, in order. Skips (with a log, never an error) a
   * malformed entry, a type that is not allowed, a file without data or bigger than {@link #MAX_BYTES},
   * and every file after the first {@link #MAX_FILES} valid ones.
   *
   * @param attachments the request's {@code attachments} array; null or empty gives an empty list
   */
  static List<FileToUpload> select(JSONArray attachments) {
    List<FileToUpload> files = new ArrayList<>();
    if (attachments == null) {
      return files;
    }
    for (int i = 0; i < attachments.length(); i++) {
      // Checked before anything is decoded: the files past the limit are never even looked at, so a
      // request with hundreds of attachments cannot make the server decode hundreds of base64 blobs.
      if (files.size() >= MAX_FILES) {
        log.info("Attachments after the first {} files not uploaded to the ticket ({} sent)", MAX_FILES,
            attachments.length());
        break;
      }
      FileToUpload file = toFile(attachments.optJSONObject(i), i);
      if (file != null) {
        files.add(file);
      }
    }
    return files;
  }

  /** One attachment entry as a file to upload, or null (logged) when it is not valid. */
  private static FileToUpload toFile(JSONObject att, int position) {
    if (att == null) {
      return null;
    }
    String name = cleanName(att.optString(FIELD_NAME, ""), position);
    String mime = allowedMimeType(att.optString(FIELD_MIME, ""), name);
    if (mime == null) {
      log.info("Attachment '{}' not uploaded to the ticket: type not allowed ({})", name,
          att.optString(FIELD_MIME, ""));
      return null;
    }
    String data = att.optString(FIELD_DATA, "");
    // The base64 text is checked before it is decoded, so a huge payload never becomes a huge array.
    if (data.isEmpty() || data.length() > encodedLimit()) {
      log.info("Attachment '{}' not uploaded to the ticket: {}", name,
          data.isEmpty() ? "no data" : "bigger than " + MAX_BYTES + " bytes");
      return null;
    }
    byte[] bytes = decode(data);
    if (bytes.length == 0 || bytes.length > MAX_BYTES) {
      log.info("Attachment '{}' not uploaded to the ticket: unreadable or bigger than {} bytes", name, MAX_BYTES);
      return null;
    }
    return new FileToUpload(name, mime, bytes);
  }

  /** Longest base64 text that can still decode to {@link #MAX_BYTES} (plus line breaks some clients add). */
  private static int encodedLimit() {
    return (MAX_BYTES / 3 + 1) * 4 + 1024;
  }

  /** The decoded bytes; empty when {@code data} is not valid base64. */
  private static byte[] decode(String data) {
    try {
      // Line breaks some clients add are fine; any other character outside the alphabet is not base64.
      return Base64.getDecoder().decode(data.replaceAll("\\s", ""));
    } catch (IllegalArgumentException e) {
      return new byte[0];
    }
  }
}
