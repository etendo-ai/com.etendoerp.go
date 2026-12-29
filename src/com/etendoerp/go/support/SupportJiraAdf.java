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

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/**
 * The comments of a support ticket as Atlassian Document Format (ADF), the body Jira Cloud's REST API v3 takes: the
 * public comment with the Copilot conversation and the internal note (a markdown subset).
 */
final class SupportJiraAdf {

  private static final String TEXT = "text";
  private static final String TYPE = "type";
  private static final String CONTENT = "content";
  private static final String STRONG = "strong";
  static final String ADDITION_TITLE = "El usuario agrega desde el chat";
  private static final Pattern INLINE = Pattern.compile("(\\*\\*[^*\\n]+\\*\\*|`[^`\\n]+`)");

  private SupportJiraAdf() {
  }

  /** The public comment with the Copilot conversation: a bold title and one paragraph per turn. */
  static JSONObject transcript(List<String> turns) {
    try {
      JSONArray blocks = new JSONArray();
      blocks.put(paragraph(new JSONArray().put(textNode(SupportJiraEscalation.TRANSCRIPT_TITLE, STRONG))));
      for (String turn : turns) {
        blocks.put(paragraph(plainNodes(turn)));
      }
      return doc(blocks);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The public comment with what the user adds to an open ticket (flag support-ticket-followup): a bold title and the
   * text as they wrote it, with no markdown interpretation.
   */
  static JSONObject addition(String text) {
    try {
      JSONArray blocks = new JSONArray();
      blocks.put(paragraph(new JSONArray().put(textNode(ADDITION_TITLE, STRONG))));
      blocks.put(paragraph(plainNodes(text)));
      return doc(blocks);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Markdown subset (bold, code, "- " bullets) as ADF, like {@code _md_to_adf_content}. */
  static JSONObject markdown(String markdown) {
    try {
      JSONArray blocks = new JSONArray();
      JSONArray items = null;
      for (String raw : markdown.split("\n")) {
        String line = raw.strip();
        if (line.isEmpty()) {
          items = flushList(blocks, items);
          continue;
        }
        if (line.startsWith("- ")) {
          if (items == null) {
            items = new JSONArray();
          }
          items.put(new JSONObject().put(TYPE, "listItem")
              .put(CONTENT, new JSONArray().put(paragraph(inlineNodes(line.substring(2))))));
        } else {
          items = flushList(blocks, items);
          blocks.put(paragraph(inlineNodes(line)));
        }
      }
      flushList(blocks, items);
      if (blocks.length() == 0) {
        blocks.put(paragraph(new JSONArray().put(textNode(markdown, null))));
      }
      return doc(blocks);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static JSONArray flushList(JSONArray blocks, JSONArray items) throws JSONException {
    if (items != null) {
      blocks.put(new JSONObject().put(TYPE, "bulletList").put(CONTENT, items));
    }
    return null;
  }

  private static JSONObject doc(JSONArray blocks) throws JSONException {
    return new JSONObject().put(TYPE, "doc").put("version", 1).put(CONTENT, blocks);
  }

  private static JSONObject paragraph(JSONArray inline) throws JSONException {
    return new JSONObject().put(TYPE, "paragraph").put(CONTENT, inline);
  }

  private static JSONObject textNode(String text, String mark) throws JSONException {
    JSONObject n = new JSONObject().put(TYPE, TEXT).put(TEXT, text);
    if (mark != null) {
      n.put("marks", new JSONArray().put(new JSONObject().put(TYPE, mark)));
    }
    return n;
  }

  private static JSONArray inlineNodes(String text) throws JSONException {
    JSONArray nodes = new JSONArray();
    Matcher m = INLINE.matcher(text);
    int last = 0;
    while (m.find()) {
      if (m.start() > last) {
        nodes.put(textNode(text.substring(last, m.start()), null));
      }
      String part = m.group();
      if (part.startsWith("**")) {
        nodes.put(textNode(part.substring(2, part.length() - 2), STRONG));
      } else {
        nodes.put(textNode(part.substring(1, part.length() - 1), "code"));
      }
      last = m.end();
    }
    if (last < text.length()) {
      nodes.put(textNode(text.substring(last), null));
    }
    if (nodes.length() == 0) {
      nodes.put(textNode(text.isEmpty() ? " " : text, null));
    }
    return nodes;
  }

  /** Text nodes separated by hard breaks (ADF text cannot hold a newline); no markdown interpretation. */
  private static JSONArray plainNodes(String text) throws JSONException {
    JSONArray nodes = new JSONArray();
    boolean first = true;
    for (String line : text.split("\n")) {
      if (line.isEmpty()) {
        continue;
      }
      if (!first) {
        nodes.put(new JSONObject().put(TYPE, "hardBreak"));
      }
      nodes.put(textNode(line, null));
      first = false;
    }
    if (nodes.length() == 0) {
      nodes.put(textNode(" ", null));
    }
    return nodes;
  }
}
