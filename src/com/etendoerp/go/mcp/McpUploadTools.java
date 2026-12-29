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

import static com.etendoerp.go.mcp.McpJsonSchema.booleanProp;
import static com.etendoerp.go.mcp.McpJsonSchema.buildObjectSchema;
import static com.etendoerp.go.mcp.McpJsonSchema.enumProp;
import static com.etendoerp.go.mcp.McpJsonSchema.stringProp;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The two consolidated upload tools (ETP-6568): {@code etendo_request_upload} and
 * {@code etendo_get_upload}. They replace the five upload tools of the image, attachment and
 * invoice-document flows, so the catalog no longer grows with each upload flow.
 *
 * <p>This class is a dispatcher and holds no upload logic. {@code purpose} chooses the handler
 * that already existed: {@link McpImageTools} (also {@code uploadImage} when {@code data_base64} is
 * sent), {@link McpAttachmentTools} and {@link McpOcrTools}. Each purpose keeps its own checks
 * exactly as they were (the attachment write tier, tenant and record check, the OCR spec
 * allow-list). What this class adds is the check that every argument belongs to the chosen purpose,
 * because one flat schema cannot say it.</p>
 *
 * <p>Inline {@code data_base64} is a property of the image flow only (decision recorded in the plan
 * of ETP-6568): attachments and staged invoices only accept the presigned PUT.</p>
 */
final class McpUploadTools {

  /** The order the purposes are published in. */
  static final List<String> ALL_PURPOSES = List.of(McpConstants.PURPOSE_IMAGE,
      McpConstants.PURPOSE_ATTACHMENT, McpConstants.PURPOSE_INVOICE_EXTRACTION);

  private static final String PARAM_SPEC = McpConstants.PARAM_SPEC;
  private static final String PARAM_ID = McpConstants.PARAM_ID;
  private static final String PARAM_ENTITY = McpConstants.PARAM_ENTITY;
  private static final String PARAM_STAGED = McpOcrTools.PARAM_STAGED_DOCUMENT_ID;

  private static final Map<String, List<String>> ARGUMENTS_BY_PURPOSE = argumentsByPurpose();

  private McpUploadTools() {
  }

  private static Map<String, List<String>> argumentsByPurpose() {
    Map<String, List<String>> byPurpose = new LinkedHashMap<>();
    byPurpose.put(McpConstants.PURPOSE_IMAGE, List.of(McpImageTools.PARAM_NAME,
        McpImageTools.PARAM_MIME_TYPE, McpImageTools.PARAM_DATA_BASE64));
    byPurpose.put(McpConstants.PURPOSE_ATTACHMENT, List.of(PARAM_SPEC, PARAM_ID, PARAM_ENTITY,
        McpAttachmentTools.PARAM_NAME, McpAttachmentTools.PARAM_MAIN, PARAM_STAGED));
    byPurpose.put(McpConstants.PURPOSE_INVOICE_EXTRACTION,
        List.of(PARAM_SPEC, McpAttachmentTools.PARAM_NAME));
    return byPurpose;
  }

  /**
   * Every argument {@code etendo_request_upload} declares, for the unknown-argument guard (IMP-40).
   * Derived from the same per-purpose table the purpose check uses, so the two cannot disagree.
   *
   * @return {@code purpose} and the union of the purposes' arguments
   */
  static java.util.Set<String> declaredArgumentNames() {
    java.util.Set<String> names = new java.util.LinkedHashSet<>();
    names.add(McpConstants.PARAM_PURPOSE);
    ARGUMENTS_BY_PURPOSE.values().forEach(names::addAll);
    return names;
  }

  /**
   * Registers the two tools. The caller has already checked the write scope.
   *
   * @param tools       the tool list being built
   * @param windowSpecs the window specs the session can address, as the CRUD tools advertise them
   */
  static void addTo(List<McpToolDefinition> tools, List<String> windowSpecs) {
    tools.add(requestUploadDefinition(windowSpecs, McpOcrToolDefinitions.supportedSpecs(windowSpecs)));
    tools.add(getUploadDefinition());
  }

  /**
   * The {@code purposes} this session can serve: the image flow always (it addresses no spec);
   * attachments when at least one window spec is reachable; invoice extraction when the OCR
   * configuration declares one of the reachable specs.
   *
   * @param windowSpecs the reachable window specs
   * @param ocrSpecs    the reachable specs the OCR configuration declares
   * @return the offered purposes, in publication order
   */
  static List<String> offeredPurposes(List<String> windowSpecs, List<String> ocrSpecs) {
    List<String> purposes = new ArrayList<>();
    purposes.add(McpConstants.PURPOSE_IMAGE);
    if (!windowSpecs.isEmpty()) {
      purposes.add(McpConstants.PURPOSE_ATTACHMENT);
    }
    if (!ocrSpecs.isEmpty()) {
      purposes.add(McpConstants.PURPOSE_INVOICE_EXTRACTION);
    }
    return purposes;
  }

  /**
   * The definition of {@code etendo_request_upload}.
   *
   * @param windowSpecs the reachable window specs (the {@code spec} enum)
   * @param ocrSpecs    the reachable specs the OCR configuration declares
   * @return the definition
   */
  static McpToolDefinition requestUploadDefinition(List<String> windowSpecs, List<String> ocrSpecs) {
    List<String> purposes = offeredPurposes(windowSpecs, ocrSpecs);
    StringBuilder description = new StringBuilder("Upload a file to Etendo. purpose chooses the flow "
        + "and the arguments it takes; an argument of another purpose is refused. Every flow "
        + "returns a single-use URL and a ready-to-run curl command (the bytes never pass through "
        + "the conversation), except purpose image with data_base64.\n- ")
        .append(McpImageToolDefinitions.REQUEST_IMAGE_UPLOAD_DESCRIPTION)
        .append("\n- ").append(McpImageToolDefinitions.UPLOAD_IMAGE_DESCRIPTION);
    if (purposes.contains(McpConstants.PURPOSE_ATTACHMENT)) {
      description.append("\n- purpose:'").append(McpConstants.PURPOSE_ATTACHMENT).append("' ")
          .append(McpAttachmentToolDefinitions.REQUEST_UPLOAD_DESCRIPTION);
    }
    if (purposes.contains(McpConstants.PURPOSE_INVOICE_EXTRACTION)) {
      description.append("\n- purpose:'").append(McpConstants.PURPOSE_INVOICE_EXTRACTION)
          .append("' ").append(McpOcrToolDefinitions.REQUEST_UPLOAD_DESCRIPTION);
    }

    Map<String, Object> props = new LinkedHashMap<>();
    props.put(McpConstants.PARAM_PURPOSE, enumProp("What the file is for: image = an image for an "
        + "image-typed field; attachment = a file attached to a document; invoice_extraction = a "
        + "supplier document to read into a purchase invoice. Only the purposes this session can "
        + "use are listed.", purposes));
    props.putAll(McpImageToolDefinitions.imageProps());
    if (!windowSpecs.isEmpty()) {
      props.put(PARAM_SPEC, enumProp("purpose attachment / invoice_extraction: the document's spec "
          + "(invoice_extraction accepts only specs the document reading supports"
          + (ocrSpecs.isEmpty() ? "" : ": " + String.join(", ", ocrSpecs)) + ").", windowSpecs));
      props.put(PARAM_ID, stringProp("purpose attachment: the id of the document the attachment "
          + "belongs to (for example a purchase invoice or an order). Required for attachment."));
      props.put(PARAM_ENTITY, stringProp("purpose attachment, optional: the spec's document entity "
          + "(its header). Omit it and the header is used; the lines of a document cannot carry "
          + "attachments."));
      props.put(McpAttachmentTools.PARAM_MAIN, booleanProp("purpose attachment, optional, default "
          + "false: true makes the file the document's main attachment (replacing the previous main "
          + "one) — what the supplier's document of a purchase invoice is."));
      props.put(PARAM_STAGED, stringProp("purpose attachment, optional: the stagedDocumentId of a "
          + "document already uploaded with purpose invoice_extraction: it is attached to this "
          + "document directly (then name is not needed and no link is returned)."));
    }
    return new McpToolDefinition(McpConstants.TOOL_NEO_REQUEST_UPLOAD, description.toString(),
        buildObjectSchema(props, List.of(McpConstants.PARAM_PURPOSE)));
  }

  /** The definition of {@code etendo_get_upload}. */
  static McpToolDefinition getUploadDefinition() {
    Map<String, Object> props = new LinkedHashMap<>();
    props.put(McpImageTools.PARAM_TOKEN, stringProp("The token returned by "
        + McpConstants.TOOL_NEO_REQUEST_UPLOAD + " with purpose image."));
    return new McpToolDefinition(McpConstants.TOOL_NEO_GET_UPLOAD,
        McpImageToolDefinitions.GET_IMAGE_UPLOAD_DESCRIPTION,
        buildObjectSchema(props, List.of(McpImageTools.PARAM_TOKEN)));
  }

  /**
   * Runs one of the two tools.
   *
   * @param toolName {@link McpConstants#TOOL_NEO_REQUEST_UPLOAD} or
   *                 {@link McpConstants#TOOL_NEO_GET_UPLOAD}
   * @param args     the tool arguments
   * @return the MCP tool result, an error content when the handler's body is an error envelope
   * @throws JSONException when a body cannot be built
   * @throws McpRoutingException (unchecked) for a missing or unknown {@code purpose}, or an argument
   *                             that does not belong to it
   */
  static JSONObject handle(String toolName, JSONObject args) throws JSONException {
    if (McpConstants.TOOL_NEO_GET_UPLOAD.equals(toolName)) {
      return McpToolResponses.imageToolResult(McpImageTools.getUpload(args));
    }
    String purpose = McpArgumentUtils.optionalString(args, McpConstants.PARAM_PURPOSE);
    if (purpose == null || purpose.isBlank()) {
      throw McpRoutingException.missingArgument("'" + McpConstants.PARAM_PURPOSE + "' is required",
          McpConstants.PARAM_PURPOSE);
    }
    List<String> allowed = ARGUMENTS_BY_PURPOSE.get(purpose);
    if (allowed == null) {
      throw McpRoutingException.unprocessable("Unknown purpose '" + purpose + "' for "
          + McpConstants.TOOL_NEO_REQUEST_UPLOAD, McpConstants.PARAM_PURPOSE, ALL_PURPOSES,
          "Retry with one of the purposes in 'available'. Nothing was uploaded.");
    }
    rejectForeignArguments(purpose, allowed, args);
    switch (purpose) {
      case McpConstants.PURPOSE_IMAGE:
        return args.has(McpImageTools.PARAM_DATA_BASE64)
            ? McpToolResponses.imageToolResult(McpImageTools.uploadImage(args))
            : McpToolResponses.imageToolResult(McpImageTools.requestUpload(args));
      case McpConstants.PURPOSE_ATTACHMENT:
        return McpAttachmentTools.handle(McpConstants.TOOL_NEO_REQUEST_ATTACHMENT_UPLOAD, args);
      default:
        return McpOcrTools.handle(McpConstants.TOOL_NEO_REQUEST_DOCUMENT_EXTRACTION_UPLOAD, args);
    }
  }

  /** Refuses the first argument that is not one of the purpose's own (and is not {@code purpose}). */
  private static void rejectForeignArguments(String purpose, List<String> allowed, JSONObject args) {
    Iterator<String> keys = args.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if (!McpConstants.PARAM_PURPOSE.equals(key) && !allowed.contains(key)) {
        throw McpRoutingException.unprocessable("Argument '" + key + "' does not belong to purpose '"
            + purpose + "'", key, allowed, "purpose '" + purpose + "' accepts only the arguments in "
            + "'available' (plus purpose). Nothing was uploaded.");
      }
    }
  }
}
