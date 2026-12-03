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

import java.io.BufferedReader;
import java.io.IOException;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.common.BoundedJsonParser;

/**
 * Request-body reading and JSON parsing for {@link SupportConversationsServlet} and its endpoint
 * helpers: a bounded read (so an oversized body is never buffered) and the {@code 413}/{@code 400}
 * error responses.
 */
final class SupportRequestBody {

  private SupportRequestBody() {
  }

  /** The body is bigger than the route allows. */
  private static final class BodyTooLargeException extends IOException {
    private static final long serialVersionUID = 1L;
  }

  /** The request body as text; throws {@link BodyTooLargeException} past {@code maxChars} (nothing more is read). */
  private static String readBody(HttpServletRequest request, int maxChars) throws IOException {
    if (request.getContentLengthLong() > maxChars) {
      throw new BodyTooLargeException();
    }
    StringBuilder sb = new StringBuilder();
    try (BufferedReader reader = request.getReader()) {
      char[] buf = new char[8192];
      int n;
      while ((n = reader.read(buf)) != -1) {
        if (sb.length() + n > maxChars) {
          throw new BodyTooLargeException();
        }
        sb.append(buf, 0, n);
      }
    }
    return sb.toString();
  }

  /**
   * Parses the request body without writing an error response on failure.
   *
   * @param request the request
   * @return the parsed object, an empty one for a blank body, or {@code null} on a parse error or a
   *     body past {@link SupportConversationsServlet#MAX_BODY_CHARS}
   */
  static JSONObject parseSilent(HttpServletRequest request) {
    try {
      String s = readBody(request, SupportConversationsServlet.MAX_BODY_CHARS).trim();
      if (s.isEmpty()) return new JSONObject();
      return BoundedJsonParser.parseObject(s);
    } catch (Exception e) {
      return null;
    }
  }

  /**
   * Parses the request body with the default limit ({@link SupportConversationsServlet#MAX_BODY_CHARS}).
   *
   * @param request the request
   * @param response the response, where the error is written
   * @return the parsed object, or {@code null} after writing the error response
   * @throws IOException if the error response cannot be written
   */
  static JSONObject parse(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    return parse(request, response, SupportConversationsServlet.MAX_BODY_CHARS);
  }

  /**
   * Same with the limit of the route: {@code 413} when the body is bigger, {@code 400} when it is not JSON.
   *
   * @param request the request
   * @param response the response, where the error is written
   * @param maxChars the largest body accepted, in characters
   * @return the parsed object, or {@code null} after writing the error response
   * @throws IOException if the error response cannot be written
   */
  static JSONObject parse(HttpServletRequest request, HttpServletResponse response, int maxChars)
      throws IOException {
    String text;
    try {
      text = readBody(request, maxChars);
    } catch (BodyTooLargeException e) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
          "Request body too large");
      return null;
    }
    try {
      return BoundedJsonParser.parseObject(text);
    } catch (JSONException e) {
      SupportConversationsServlet.writeError(response, HttpServletResponse.SC_BAD_REQUEST, "Invalid JSON body");
      return null;
    }
  }
}
