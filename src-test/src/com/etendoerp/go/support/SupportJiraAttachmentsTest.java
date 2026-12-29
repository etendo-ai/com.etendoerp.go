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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SupportJiraAttachments}: which of the chat's files go to the support ticket
 * (Epic ETP-3504, F4). Same types and limits as ValerIA's.
 *
 * @covers com.etendoerp.go.support.SupportJiraAttachments
 */
class SupportJiraAttachmentsTest {

  private static String b64(String text) {
    return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }

  private static JSONObject att(String name, String mime, String data) throws Exception {
    return new JSONObject().put("name", name).put("mimeType", mime).put("data", data);
  }

  @Test
  @DisplayName("Allowed types: images, PDF, Word, Excel, CSV, text and Markdown go as they are, in order")
  void allowedTypes() throws Exception {
    JSONArray in = new JSONArray()
        .put(att("a.png", "image/png", b64("1")))
        .put(att("b.pdf", "application/pdf", b64("2")))
        .put(att("c.docx", SupportJiraAttachments.MIME_DOCX, b64("3")))
        .put(att("d.xlsx", SupportJiraAttachments.MIME_XLSX, b64("4")))
        .put(att("e.csv", "text/csv", b64("5")))
        .put(att("f.txt", "text/plain", b64("6")))
        .put(att("g.md", "text/markdown", b64("7")))
        .put(att("h.JPG", "image/jpeg", b64("8")));

    List<SupportJiraAttachments.FileToUpload> out = SupportJiraAttachments.select(in);

    assertEquals(8, out.size());
    assertEquals("a.png", out.get(0).name);
    assertEquals("application/pdf", out.get(1).mimeType);
    assertEquals("3", new String(out.get(2).bytes, StandardCharsets.UTF_8));
    assertEquals("h.JPG", out.get(7).name);
  }

  @Test
  @DisplayName("Skipped (never an error): audio, video, zip, executables, svg, no data, bad base64, non-objects")
  void skippedTypesAndBadEntries() throws Exception {
    JSONArray in = new JSONArray()
        .put(att("voz.mp3", "audio/mpeg", b64("x")))
        .put(att("peli.mp4", "video/mp4", b64("x")))
        .put(att("todo.zip", "application/zip", b64("x")))
        .put(att("run.exe", "application/octet-stream", b64("x")))
        .put(att("logo.svg", "image/svg+xml", b64("<svg/>")))
        .put(att("vacio.pdf", "application/pdf", ""))
        .put(att("roto.pdf", "application/pdf", "###no es base64###"))
        .put("texto suelto")
        .put(att("ok.pdf", "application/pdf", b64("pdf")));

    List<SupportJiraAttachments.FileToUpload> out = SupportJiraAttachments.select(in);

    assertEquals(1, out.size());
    assertEquals("ok.pdf", out.get(0).name);
    assertTrue(SupportJiraAttachments.select(null).isEmpty());
    assertTrue(SupportJiraAttachments.select(new JSONArray()).isEmpty());
  }

  @Test
  @DisplayName("A browser that sends no type (or octet-stream) is read by the file extension; an unknown extension is skipped")
  void typeFromExtension() {
    assertEquals(SupportJiraAttachments.MIME_DOCX, SupportJiraAttachments.allowedMimeType("", "Contrato.DOCX"));
    assertEquals("application/pdf", SupportJiraAttachments.allowedMimeType("application/octet-stream", "x.pdf"));
    assertEquals("text/csv", SupportJiraAttachments.allowedMimeType("text/csv; charset=utf-8", "x.csv"));
    assertNull(SupportJiraAttachments.allowedMimeType("", "x.exe"));
    assertNull(SupportJiraAttachments.allowedMimeType(null, null));
    assertNull(SupportJiraAttachments.allowedMimeType("text/html", "x.html"));
  }

  @Test
  @DisplayName("Size: exactly 10 MB goes, one byte more is skipped; the base64 is checked before decoding")
  void sizeLimit() throws Exception {
    byte[] max = new byte[SupportJiraAttachments.MAX_BYTES];
    byte[] over = new byte[SupportJiraAttachments.MAX_BYTES + 1];
    JSONArray in = new JSONArray()
        .put(att("max.pdf", "application/pdf", Base64.getEncoder().encodeToString(max)))
        .put(att("over.pdf", "application/pdf", Base64.getEncoder().encodeToString(over)))
        .put(att("huge.pdf", "application/pdf", "A".repeat(20 * 1024 * 1024)));

    List<SupportJiraAttachments.FileToUpload> out = SupportJiraAttachments.select(in);

    assertEquals(1, out.size());
    assertEquals("max.pdf", out.get(0).name);
    assertEquals(SupportJiraAttachments.MAX_BYTES, out.get(0).bytes.length);
  }

  @Test
  @DisplayName("Count: only the first 10 valid files; skipped ones do not use up a place")
  void countLimit() throws Exception {
    JSONArray in = new JSONArray().put(att("no.exe", "application/x-msdownload", b64("x")));
    for (int i = 1; i <= 13; i++) {
      in.put(att("f" + i + ".txt", "text/plain", b64("n" + i)));
    }

    List<SupportJiraAttachments.FileToUpload> out = SupportJiraAttachments.select(in);

    assertEquals(SupportJiraAttachments.MAX_FILES, out.size());
    assertEquals("f1.txt", out.get(0).name);
    assertEquals("f10.txt", out.get(9).name);
  }

  @Test
  @DisplayName("File names: no path, no quotes or control characters, never empty, never longer than 120 (extension kept)")
  void names() throws Exception {
    assertEquals("factura.pdf", SupportJiraAttachments.cleanName("C:\\Users\\ana\\factura.pdf", 0));
    assertEquals("passwd", SupportJiraAttachments.cleanName("../../etc/passwd", 0));
    assertEquals("a_b_c.txt", SupportJiraAttachments.cleanName("a\"b\r\nc.txt", 0).replace("__", "_"));
    assertEquals("archivo_3", SupportJiraAttachments.cleanName("", 2));
    String longName = SupportJiraAttachments.cleanName("x".repeat(300) + ".pdf", 0);
    assertEquals(120, longName.length());
    assertTrue(longName.endsWith(".pdf"));

    List<SupportJiraAttachments.FileToUpload> out = SupportJiraAttachments.select(
        new JSONArray().put(new JSONObject().put("mimeType", "image/png").put("data", b64("x"))));
    assertEquals("archivo_1", out.get(0).name, "a file with no name still goes");
  }

  /** An array that counts how many entries the code even looks at. */
  private static final class CountingArray extends JSONArray {
    int looked;

    @Override
    public JSONObject optJSONObject(int index) {
      looked++;
      return super.optJSONObject(index);
    }
  }

  @Test
  @DisplayName("Count: once MAX_FILES are taken the rest is not even looked at (never decoded), however many are sent")
  void countLimitStopsBeforeDecoding() throws Exception {
    CountingArray in = new CountingArray();
    for (int i = 1; i <= 10; i++) {
      in.put(att("f" + i + ".txt", "text/plain", b64("n" + i)));
    }
    for (int i = 0; i < 500; i++) {
      in.put(att("extra" + i + ".txt", "text/plain", b64("x".repeat(1000))));
    }

    List<SupportJiraAttachments.FileToUpload> out = SupportJiraAttachments.select(in);

    assertEquals(SupportJiraAttachments.MAX_FILES, out.size());
    assertEquals(SupportJiraAttachments.MAX_FILES, in.looked, "the 490 after the tenth were not touched");
  }
}
