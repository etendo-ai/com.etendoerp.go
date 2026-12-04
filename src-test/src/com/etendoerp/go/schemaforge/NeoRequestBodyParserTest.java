/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.etendoerp.go.common.MalformedJsonException;

/**
 * Unit tests for {@link NeoRequestBodyParser}.
 *
 * @covers com.etendoerp.go.schemaforge.NeoRequestBodyParser
 */
class NeoRequestBodyParserTest {

  @Nested
  @DisplayName("parseJsonObjectSafely")
  class ParseJsonObjectSafely {

    @Test
    void normalValidJsonObject() throws Exception {
      JSONObject result = NeoRequestBodyParser.parseJsonObjectSafely("{\"name\":\"test\",\"count\":42}");
      assertEquals("test", result.getString("name"));
      assertEquals(42, result.getInt("count"));
    }

    @Test
    void truncatedBodyStackBreakerThrowsJsonException() {
      // Jettison's recursion on truncated array tokens ("{\"x\":[") normally ends in StackOverflowError
      JSONException ex = assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonObjectSafely("{\"x\":["));
      assertNotNull(ex.getMessage());
    }

    /** A trailing comma inside an array makes jettison append nulls until OutOfMemoryError. */
    @Test
    void trailingCommaInArrayThrowsMalformedJson() {
      assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonObjectSafely("{\"x\":[1,"));
    }

    @ParameterizedTest
    @MethodSource("com.etendoerp.go.common.BoundedJsonParserTest#stackBreakingBodies")
    void parserBreakingJsonThrowsMalformedJson(String body) {
      assertThrows(MalformedJsonException.class,
          () -> NeoRequestBodyParser.parseJsonObjectSafely(body));
    }

    @Test
    void deeplyNestedArraysStackBreakerThrowsJsonException() {
      // ~40 KB body with 20,000 nested brackets fails depth pre-scan
      String deep = "{\"events\":" + "[".repeat(20_000) + "]".repeat(20_000) + "}";
      JSONException ex = assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonObjectSafely(deep));
      assertTrue(ex.getMessage().contains("nested deeper than"));
    }

    @Test
    void deeplyNestedObjectsStackBreakerThrowsJsonException() {
      int levels = NeoRequestBodyParser.MAX_JSON_DEPTH + 1;
      String deep = "{\"a\":".repeat(levels) + "1" + "}".repeat(levels);
      JSONException ex = assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonObjectSafely(deep));
      assertTrue(ex.getMessage().contains("nested deeper than"));
    }

    @Test
    void depthLimitBoundaries() throws Exception {
      // Exactly MAX_JSON_DEPTH levels of nesting is accepted
      String valid = "{\"lvl\":".repeat(NeoRequestBodyParser.MAX_JSON_DEPTH - 1) + "{\"val\":1}"
          + "}".repeat(NeoRequestBodyParser.MAX_JSON_DEPTH - 1);
      JSONObject ok = NeoRequestBodyParser.parseJsonObjectSafely(valid);
      assertNotNull(ok);

      // One level more is refused
      String exceeded = "{\"lvl\":".repeat(NeoRequestBodyParser.MAX_JSON_DEPTH) + "{\"val\":1}"
          + "}".repeat(NeoRequestBodyParser.MAX_JSON_DEPTH);
      JSONException ex = assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonObjectSafely(exceeded));
      assertTrue(ex.getMessage().contains("nested deeper than"));
    }

    @Test
    void customDepthLimitEnforced() throws Exception {
      String fourLevels = "{\"a\":{\"b\":{\"c\":{\"d\":1}}}}";
      JSONObject ok = NeoRequestBodyParser.parseJsonObjectSafely(fourLevels, 4);
      assertNotNull(ok);

      JSONException ex = assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonObjectSafely(fourLevels, 3));
      assertTrue(ex.getMessage().contains("nested deeper than 3"));
    }

    @Test
    void nullThrowsJsonException() {
      assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonObjectSafely(null));
    }

    /** The message reaches 400 responses and logs; it must not carry the client's body. */
    @Test
    void syntaxErrorMessageDoesNotEchoTheBody() {
      JSONException ex = assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonObjectSafely("{\"password\":\"hunter2\" x}"));
      assertFalse(ex.getMessage().contains("hunter2"), ex.getMessage());
    }

    @Test
    void bracketsInsideStringsDoNotCountTowardDepth() throws Exception {
      String json = "{\"string\":\"" + "[".repeat(100) + "\",\"num\":123}";
      JSONObject parsed = NeoRequestBodyParser.parseJsonObjectSafely(json);
      assertEquals(123, parsed.getInt("num"));
    }

    @Test
    void escapedQuotesInsideStringsHandledCorrectly() throws Exception {
      String json = "{\"str\":\"hello \\\"world\\\" [[[\",\"active\":true}";
      JSONObject parsed = NeoRequestBodyParser.parseJsonObjectSafely(json);
      assertTrue(parsed.getBoolean("active"));
    }
  }

  @Nested
  @DisplayName("parseJsonArraySafely")
  class ParseJsonArraySafely {

    @Test
    void normalValidJsonArray() throws Exception {
      JSONArray result = NeoRequestBodyParser.parseJsonArraySafely("[\"a\", \"b\", 3]");
      assertEquals(3, result.length());
      assertEquals("a", result.getString(0));
      assertEquals(3, result.getInt(2));
    }

    @Test
    void truncatedArrayStackBreakerThrowsJsonException() {
      JSONException ex = assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonArraySafely("[{\"x\":["));
      assertNotNull(ex.getMessage());
    }

    @Test
    void trailingCommaInArrayThrowsMalformedJson() {
      assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonArraySafely("[{\"x\":[1,"));
    }

    @ParameterizedTest
    @MethodSource("com.etendoerp.go.common.BoundedJsonParserTest#stackBreakingBodies")
    void parserBreakingJsonThrowsMalformedJson(String body) {
      assertThrows(MalformedJsonException.class,
          () -> NeoRequestBodyParser.parseJsonArraySafely(body));
    }

    @Test
    void deeplyNestedArrayStackBreakerThrowsJsonException() {
      String deep = "[".repeat(20_000) + "]".repeat(20_000);
      JSONException ex = assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonArraySafely(deep));
      assertTrue(ex.getMessage().contains("nested deeper than"));
    }

    @Test
    void customDepthLimitEnforced() throws Exception {
      assertEquals(1, NeoRequestBodyParser.parseJsonArraySafely("[[[1]]]", 3).length());
      assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonArraySafely("[[[1]]]", 2));
    }

    @Test
    void nullThrowsJsonException() {
      assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonArraySafely(null));
    }

    @Test
    void bracketsInsideStringsInArrayDoNotCountTowardDepth() throws Exception {
      String json = "[\"" + "[".repeat(100) + "\", \"ok\"]";
      JSONArray parsed = NeoRequestBodyParser.parseJsonArraySafely(json);
      assertEquals(2, parsed.length());
      assertEquals("ok", parsed.getString(1));
    }
  }

  /**
   * The depth rule of the delegated scan, through the facade: only real nesting counts, so
   * brackets inside strings (escaped quotes honoured) never reach the limit.
   */
  @Nested
  @DisplayName("depth limit")
  class DepthLimit {

    @Test
    void nullIsMalformed() {
      assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonObjectSafely(null, 32));
    }

    @Test
    void shallowJsonIsAccepted() throws Exception {
      assertNotNull(NeoRequestBodyParser.parseJsonObjectSafely("{\"a\":[1,2,{\"b\":3}]}", 32));
    }

    @Test
    void deepJsonIsRefused() {
      String deep = "[".repeat(33) + "]".repeat(33);
      assertThrows(MalformedJsonException.class, () ->
          NeoRequestBodyParser.parseJsonArraySafely(deep, 32));
    }

    @Test
    void bracketsInStringIgnored() throws Exception {
      String body = "{\"a\":\"" + "{[{[{[{[".repeat(10) + "\"}";
      assertNotNull(NeoRequestBodyParser.parseJsonObjectSafely(body, 5));
    }

    @Test
    void escapedQuoteInsideStringHandled() throws Exception {
      String body = "{\"a\":\"quote \\\" inside " + "[[[[".repeat(10) + "\"}";
      assertNotNull(NeoRequestBodyParser.parseJsonObjectSafely(body, 5));
    }
  }

  @Nested
  @DisplayName("parseOptionalJsonObject")
  class ParseOptional {
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "   ", "\t" })
    void blankOrNullReturnsNull(String input) throws Exception {
      JSONObject result = NeoRequestBodyParser.parseOptionalJsonObject(input);
      assertNull(result);
    }

    @Test
    void validJsonReturnsObject() throws Exception {
      JSONObject result = NeoRequestBodyParser.parseOptionalJsonObject("{\"key\":\"value\"}");
      assertNotNull(result);
      assertEquals("value", result.getString("key"));
    }

    @Test
    void malformedJsonThrowsException() {
      assertThrows(JSONException.class, () ->
          NeoRequestBodyParser.parseOptionalJsonObject("{\"x\":["));
    }
  }

  @Nested
  @DisplayName("parseJsonObjectOrEmpty")
  class ParseOrEmpty {
    @Test
    void blankStringReturnsEmptyJsonObject() throws Exception {
      JSONObject result = NeoRequestBodyParser.parseJsonObjectOrEmpty("");
      assertNotNull(result);
      assertEquals(0, result.length());
    }

    @Test
    void validJsonReturnsObject() throws Exception {
      JSONObject result = NeoRequestBodyParser.parseJsonObjectOrEmpty("{\"a\":1}");
      assertEquals(1, result.getInt("a"));
    }

    @Test
    void malformedJsonThrowsException() {
      assertThrows(JSONException.class, () ->
          NeoRequestBodyParser.parseJsonObjectOrEmpty("{\"x\":["));
    }
  }

  @Nested
  @DisplayName("parseJsonObject")
  class ParseJson {
    @Test
    void validJsonParsesCorrectly() throws Exception {
      JSONObject result = NeoRequestBodyParser.parseJsonObject("{\"name\":\"test\",\"count\":42}");
      assertEquals("test", result.getString("name"));
      assertEquals(42, result.getInt("count"));
    }

    @Test
    void invalidJsonThrowsException() {
      assertThrows(JSONException.class, () ->
          NeoRequestBodyParser.parseJsonObject("not json"));
    }

    @Test
    void truncatedStackBreakerThrowsException() {
      assertThrows(JSONException.class, () ->
          NeoRequestBodyParser.parseJsonObject("{\"x\":["));
    }

    /** Every NEO caller maps a JSONException to its 400; an Error would escape all of them. */
    @ParameterizedTest
    @MethodSource("com.etendoerp.go.common.BoundedJsonParserTest#stackBreakingBodies")
    void parserBreakingJsonThrowsMalformedJson(String body) {
      assertThrows(MalformedJsonException.class,
          () -> NeoRequestBodyParser.parseJsonObject(body));
    }
  }

  /** ETP-4558: a JSON body over the limit is refused with a fixed, non-sensitive message. */
  @Nested
  @DisplayName("readRequestBody size limit")
  class BodySizeLimit {

    private javax.servlet.http.HttpServletRequest request(byte[] body, long declaredLength)
        throws java.io.IOException {
      javax.servlet.http.HttpServletRequest request =
          org.mockito.Mockito.mock(javax.servlet.http.HttpServletRequest.class);
      org.mockito.Mockito.when(request.getContentLengthLong()).thenReturn(declaredLength);
      java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(body);
      org.mockito.Mockito.when(request.getInputStream())
          .thenReturn(new javax.servlet.ServletInputStream() {
            @Override
            public int read() {
              return in.read();
            }

            @Override
            public boolean isFinished() {
              return in.available() == 0;
            }

            @Override
            public boolean isReady() {
              return true;
            }

            @Override
            public void setReadListener(javax.servlet.ReadListener listener) {
              // Blocking reads only: no listener is ever registered in these tests.
            }
          });
      return request;
    }

    @Test
    @DisplayName("refuses by the declared length")
    void refusedByDeclaredLength() throws Exception {
      MalformedJsonException e = assertThrows(NeoRequestBodyParser.BodyTooLargeException.class,
          () -> NeoRequestBodyParser.readRequestBody(
              request(new byte[0], NeoRequestBodyParser.MAX_JSON_BODY_BYTES + 1L)));
      assertEquals("Request body too large (limit 16 MB)", e.getMessage());
    }

    /**
     * The cap is sized for the one JSON caller that carries a file (the bank-statement import,
     * {@code contentBase64}): the largest file the platform accepts, base64-encoded, still fits.
     */
    @Test
    @DisplayName("fits the largest accepted file encoded as base64")
    void fitsTheLargestAcceptedFileAsBase64() {
      long largestFile = NeoAttachmentPolicy.MAX_SIZE_MB * 1024L * 1024L;
      long base64 = 4 * ((largestFile + 2) / 3);
      assertTrue(base64 < NeoRequestBodyParser.MAX_JSON_BODY_BYTES);
    }

    @Test
    @DisplayName("an oversized body answers a structured 400 that names only the limit")
    void oversizedBodyAnswersAStructured400() throws Exception {
      NeoResponse response = NeoRequestBodyParser.invalidBodyResponse(
          new NeoRequestBodyParser.BodyTooLargeException());
      assertEquals(400, response.getHttpStatus());
      org.codehaus.jettison.json.JSONObject error = response.getBody().getJSONObject("error");
      assertEquals("REQUEST_TOO_LARGE", error.getString("code"));
      assertEquals("Request body too large (limit 16 MB)", error.getString("message"));
      assertEquals(400, error.getInt("status"));
    }

    @Test
    @DisplayName("refuses while reading when no length was declared")
    void refusedWhileReading() throws Exception {
      byte[] big = new byte[NeoRequestBodyParser.MAX_JSON_BODY_BYTES + 1];
      MalformedJsonException e = assertThrows(NeoRequestBodyParser.BodyTooLargeException.class,
          () -> NeoRequestBodyParser.readRequestBody(request(big, -1)));
      assertFalse(e.getMessage().contains("Exception"));
    }

    @Test
    @DisplayName("reads a normal body whole")
    void readsANormalBody() throws Exception {
      assertEquals("{\"a\":1}", NeoRequestBodyParser.readRequestBody(request(
          "{\"a\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8), 7)));
    }
  }
}
