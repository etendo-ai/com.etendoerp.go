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

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.BoundedJsonParser;
import com.etendoerp.go.common.MalformedJsonException;

/**
 * JSON request-body parsing helpers extracted from {@link NeoServlet}.
 *
 * <p>Every parse delegates to {@link BoundedJsonParser}, the single validator of client JSON: a
 * body that is malformed, truncated or nested too deep is a {@link MalformedJsonException} (still
 * a {@code JSONException}, so existing 400 mappings keep working), never a jettison
 * {@code Error} and never a message that echoes the body.</p>
 */
public final class NeoRequestBodyParser {

  /** Deepest array/object nesting accepted by the one-argument parse methods. */
  public static final int MAX_JSON_DEPTH = BoundedJsonParser.DEFAULT_MAX_DEPTH;

  /**
   * Largest JSON request body {@link #readRequestBody} accepts (ETP-4558): 16 MB. The container's
   * {@code maxRequestSize} only bounds multipart requests, so without this a JSON body was read whole
   * whatever its size, before any validation could run.
   *
   * <p>Sized from the callers, not guessed. Every JSON body of {@code /sws/neo} is read here — CRUD
   * writes ({@code NeoCrudHandler}), {@code /batch}, actions, callouts, process and report specs, and
   * the small built-in endpoints — and the only one that carries a file is the bank-statement
   * import/preview action ({@code contentBase64}). The largest file the platform accepts anywhere is
   * {@link NeoAttachmentPolicy#MAX_SIZE_MB} (10 MB; images have the same cap and are uploaded raw, not
   * through this method). Base64 makes that 13.3 MB, so 16 MB leaves room for the envelope while
   * still bounding what a client can make the server buffer.</p>
   */
  public static final int MAX_JSON_BODY_BYTES = 16 * 1024 * 1024;

  /** Stable {@code error.code} of the refusal of an oversized body. */
  public static final String CODE_REQUEST_TOO_LARGE = "REQUEST_TOO_LARGE";

  private static final String TOO_LARGE_MESSAGE =
      "Request body too large (limit " + MAX_JSON_BODY_BYTES / (1024 * 1024) + " MB)";

  /**
   * The body exceeded {@link #MAX_JSON_BODY_BYTES}. A {@link MalformedJsonException}, so every
   * caller that already answers an unreadable body with a 400 keeps doing so; callers that answer
   * through {@link #invalidBodyResponse} also get the stable {@link #CODE_REQUEST_TOO_LARGE}.
   */
  public static final class BodyTooLargeException extends MalformedJsonException {

    private static final long serialVersionUID = 1L;

    /** The refusal; its message names only the limit. */
    public BodyTooLargeException() {
      super(TOO_LARGE_MESSAGE);
    }
  }

  private NeoRequestBodyParser() {
  }

  /**
   * Reads the entire HTTP request body as a UTF-8 string.
   *
   * @param request the HTTP request whose body is read
   * @return the request body text decoded as UTF-8
   * @throws IOException if an I/O error occurs while reading the request input stream
   * @throws BodyTooLargeException if the body exceeds {@link #MAX_JSON_BODY_BYTES}, by its declared
   *     length or while reading; the message states only the limit, never the body
   */
  public static String readRequestBody(HttpServletRequest request)
      throws IOException, BodyTooLargeException {
    if (request.getContentLengthLong() > MAX_JSON_BODY_BYTES) {
      throw new BodyTooLargeException();
    }
    byte[] bytes = request.getInputStream().readNBytes(MAX_JSON_BODY_BYTES + 1);
    if (bytes.length > MAX_JSON_BODY_BYTES) {
      throw new BodyTooLargeException();
    }
    return new String(bytes, StandardCharsets.UTF_8);
  }

  /**
   * Reads the body through {@link HttpServletRequest#getReader()} with its line breaks dropped, as
   * the MCP JSON-RPC endpoint always read it, under the same {@link #MAX_JSON_BODY_BYTES} cap (by
   * declared length and while reading, in chunks, so nothing past the cap is buffered).
   *
   * @param request the HTTP request whose body is read
   * @return the body text without line breaks
   * @throws IOException if the body cannot be read
   * @throws BodyTooLargeException if the body exceeds the cap
   */
  public static String readRequestLines(HttpServletRequest request)
      throws IOException, BodyTooLargeException {
    if (request.getContentLengthLong() > MAX_JSON_BODY_BYTES) {
      throw new BodyTooLargeException();
    }
    StringBuilder sb = new StringBuilder();
    char[] chunk = new char[8192];
    try (java.io.BufferedReader reader = request.getReader()) {
      int read;
      while ((read = reader.read(chunk)) != -1) {
        appendWithoutLineBreaks(sb, chunk, read);
        if (sb.length() > MAX_JSON_BODY_BYTES) {
          throw new BodyTooLargeException();
        }
      }
    }
    return sb.toString();
  }

  private static void appendWithoutLineBreaks(StringBuilder sb, char[] chunk, int length) {
    for (int i = 0; i < length; i++) {
      if (chunk[i] != '\n' && chunk[i] != '\r') {
        sb.append(chunk[i]);
      }
    }
  }

  /**
   * The 400 for a body the client sent that could not be read as JSON: for an oversized one
   * {@code {"error":{"code":"REQUEST_TOO_LARGE","message":…,"status":400}}}, otherwise the
   * historical {@code "Invalid JSON body: …"} message. Neither echoes the body.
   *
   * @param e the refusal of {@link #readRequestBody} or of the parser
   * @return the response to write
   */
  static NeoResponse invalidBodyResponse(JSONException e) {
    if (!(e instanceof BodyTooLargeException)) {
      return NeoResponse.error(HttpServletResponse.SC_BAD_REQUEST,
          "Invalid JSON body: " + e.getMessage());
    }
    try {
      JSONObject error = new JSONObject()
          .put("code", CODE_REQUEST_TOO_LARGE)
          .put("message", TOO_LARGE_MESSAGE)
          .put("status", HttpServletResponse.SC_BAD_REQUEST);
      return NeoResponse.error(HttpServletResponse.SC_BAD_REQUEST,
          new JSONObject().put("error", error));
    } catch (JSONException jsonError) {
      return NeoResponse.error(HttpServletResponse.SC_BAD_REQUEST, TOO_LARGE_MESSAGE);
    }
  }

  /**
   * Answers a body the client sent that could not be read as JSON, as {@link #invalidBodyResponse}
   * describes: the oversized case written whole (it carries a code), the rest through
   * {@link NeoServlet#sendError}, as every caller always answered it.
   *
   * @param servlet  the servlet that writes the answer
   * @param response the HTTP response
   * @param e        the refusal of {@link #readRequestBody} or of the parser
   * @throws IOException if the response cannot be written
   */
  static void sendInvalidBody(NeoServlet servlet, HttpServletResponse response, JSONException e)
      throws IOException {
    if (e instanceof BodyTooLargeException) {
      servlet.writeResponse(response, invalidBodyResponse(e));
    } else {
      servlet.sendError(response, HttpServletResponse.SC_BAD_REQUEST,
          "Invalid JSON body: " + e.getMessage());
    }
  }

  /**
   * Parses {@code json} into a {@link JSONObject}, nested at most {@value #MAX_JSON_DEPTH} levels.
   *
   * @param json the JSON string to parse
   * @return the parsed {@link JSONObject}
   * @throws MalformedJsonException if {@code json} is null, malformed, too deep, or not an object
   */
  public static JSONObject parseJsonObjectSafely(String json) throws MalformedJsonException {
    return BoundedJsonParser.parseObject(json);
  }

  /**
   * Parses {@code json} into a {@link JSONObject}, nested at most {@code maxDepth} levels.
   *
   * @param json the JSON string to parse
   * @param maxDepth the maximum allowed nesting depth
   * @return the parsed {@link JSONObject}
   * @throws MalformedJsonException if {@code json} is null, malformed, too deep, or not an object
   */
  public static JSONObject parseJsonObjectSafely(String json, int maxDepth)
      throws MalformedJsonException {
    return BoundedJsonParser.parseObject(json, maxDepth);
  }

  /**
   * Parses {@code json} into a {@link JSONArray}, nested at most {@value #MAX_JSON_DEPTH} levels.
   *
   * @param json the JSON string to parse
   * @return the parsed {@link JSONArray}
   * @throws MalformedJsonException if {@code json} is null, malformed, too deep, or not an array
   */
  public static JSONArray parseJsonArraySafely(String json) throws MalformedJsonException {
    return BoundedJsonParser.parseArray(json);
  }

  /**
   * Parses {@code json} into a {@link JSONArray}, nested at most {@code maxDepth} levels.
   *
   * @param json the JSON string to parse
   * @param maxDepth the maximum allowed nesting depth
   * @return the parsed {@link JSONArray}
   * @throws MalformedJsonException if {@code json} is null, malformed, too deep, or not an array
   */
  public static JSONArray parseJsonArraySafely(String json, int maxDepth)
      throws MalformedJsonException {
    return BoundedJsonParser.parseArray(json, maxDepth);
  }

  /**
   * Parses {@code bodyStr} into a {@link JSONObject}, or returns {@code null} if blank.
   *
   * @param bodyStr the raw JSON string or blank input
   * @return the parsed {@link JSONObject}, or {@code null} if {@code bodyStr} is blank
   * @throws MalformedJsonException if {@code bodyStr} is non-blank but malformed or too deep
   */
  public static JSONObject parseOptionalJsonObject(String bodyStr) throws MalformedJsonException {
    if (StringUtils.isBlank(bodyStr)) {
      return null;
    }
    return parseJsonObjectSafely(bodyStr);
  }

  /**
   * Parses {@code bodyStr} into a {@link JSONObject}, returning an empty object if blank.
   *
   * @param bodyStr the raw JSON string or blank input
   * @return the parsed {@link JSONObject}, or a new empty {@link JSONObject} if blank
   * @throws MalformedJsonException if {@code bodyStr} is non-blank but malformed or too deep
   */
  public static JSONObject parseJsonObjectOrEmpty(String bodyStr) throws MalformedJsonException {
    JSONObject parsed = parseOptionalJsonObject(bodyStr);
    return parsed != null ? parsed : new JSONObject();
  }

  /**
   * Parses {@code bodyStr} into a {@link JSONObject} with the default max depth.
   *
   * @param bodyStr the raw JSON string
   * @return the parsed {@link JSONObject}
   * @throws MalformedJsonException if {@code bodyStr} is null, malformed, or too deep
   */
  public static JSONObject parseJsonObject(String bodyStr) throws MalformedJsonException {
    return parseJsonObjectSafely(bodyStr);
  }
}
