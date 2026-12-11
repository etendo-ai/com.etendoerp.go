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

package com.etendoerp.go.mcp;

import static com.etendoerp.go.mcp.McpJsonSchema.enumProp;
import static com.etendoerp.go.mcp.McpJsonSchema.stringProp;

import java.util.LinkedHashMap;
import java.util.Map;

import com.etendoerp.go.schemaforge.util.NeoImageHelper;

/**
 * The descriptions and argument schemas of the image flow (ETP-5184), split out of
 * {@link ToolRegistry} (java:S1448). Since ETP-6568 the flow is published as
 * {@code etendo_request_upload} with {@code purpose:"image"} and {@code etendo_get_upload}
 * ({@link McpUploadTools} composes these pieces); the runtime is {@link McpImageTools}.
 *
 * <p>Built-in and type-driven, not spec-driven: it creates an AD_Image row and nothing else, and
 * the same flow serves every image-typed field in the instance.</p>
 */
final class McpImageToolDefinitions {

  private McpImageToolDefinitions() {
  }

  /**
   * The ticket flow of {@code purpose:"image"} (no {@code data_base64}).
   *
   * <p>Held as a constant because a test asserts it names the cheap path and the cap: the guidance
   * an agent reads and the validation the server enforces must not be able to drift apart.
   */
  static final String REQUEST_IMAGE_UPLOAD_DESCRIPTION =
      "purpose:'" + McpConstants.PURPOSE_IMAGE + "' returns a single-use URL to upload an image to "
      + "Etendo, plus a ready-to-run curl command. Prefer it over sending "
      + McpImageTools.PARAM_DATA_BASE64 + " whenever you can run a shell "
      + "command or the user can open a link: the image bytes never pass through the conversation, "
      + "so it costs almost no tokens. After the upload succeeds you get an imageId — write it to "
      + "any field of type 'image' with etendo_update. The URL works exactly once and expires in 10 "
      + "minutes.";

  /** The inline flow of {@code purpose:"image"} (with {@code data_base64}). See above for why it is a constant. */
  static final String UPLOAD_IMAGE_DESCRIPTION =
      "purpose:'" + McpConstants.PURPOSE_IMAGE + "' with " + McpImageTools.PARAM_DATA_BASE64
      + " uploads an image inline as base64 and returns its imageId. Use only for images under "
      + "256 KB: base64 in a tool argument is model output, so ~100 KB of image costs ~100k tokens. "
      + "If you can run a shell command, omit " + McpImageTools.PARAM_DATA_BASE64 + " and use the "
      + "upload link instead. image/png or image/jpeg only; resize to max 1024 px on the long side "
      + "before encoding. Only the image purpose accepts " + McpImageTools.PARAM_DATA_BASE64 + ".";

  /** Description of {@link McpConstants#TOOL_NEO_GET_UPLOAD}. */
  static final String GET_IMAGE_UPLOAD_DESCRIPTION =
      "Looks up an image upload ticket returned by " + McpConstants.TOOL_NEO_REQUEST_UPLOAD
      + " (purpose:'" + McpConstants.PURPOSE_IMAGE + "') and reports whether the file has arrived, "
      + "plus the imageId once it has. Use it only when you did not see the output of the upload "
      + "itself — the PUT already returns the imageId. It knows image tickets only: an attachment "
      + "upload is checked with " + McpConstants.TOOL_NEO_LIST_ATTACHMENTS + ", a staged invoice "
      + "document with " + McpConstants.TOOL_NEO_EXTRACT_INVOICE_DOCUMENT + ".";

  /**
   * The arguments of the image flow, in the order they are published.
   *
   * @return {@code name}, {@code mime_type} and {@code data_base64}, each saying that it belongs to
   *         {@code purpose:"image"}
   */
  static Map<String, Object> imageProps() {
    Map<String, Object> props = new LinkedHashMap<>();
    props.put(McpImageTools.PARAM_NAME, stringProp("purpose image: optional name for the stored "
        + "image (defaults to 'image'). purpose attachment / invoice_extraction: the file name WITH "
        + "its extension, see their descriptions."));
    props.put(McpImageTools.PARAM_MIME_TYPE, enumProp("purpose image only, optional. Expected type: "
        + "omit it and the type is detected from the uploaded bytes; if you do send it, it is "
        + "cross-checked against them and a mismatch is rejected.",
        NeoImageHelper.ALLOWED_MIME_TYPES));
    props.put(McpImageTools.PARAM_DATA_BASE64, stringProp("purpose image only, optional. The image "
        + "file encoded as base64 (a 'data:image/png;base64,' prefix is accepted and stripped). Hard "
        + "limit: 256 KB decoded — over that the call is rejected and points you at the upload link "
        + "(omit this argument)."));
    return props;
  }
}
