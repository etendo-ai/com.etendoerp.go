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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.agentchat;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.criterion.Restrictions;
import org.openbravo.base.exception.OBException;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;

import com.etendoerp.copilot.data.Conversation;
import com.etendoerp.copilot.data.Message;
import com.etendoerp.copilot.util.ConversationWriteUtils;
import com.etendoerp.copilot.util.CopilotConstants;
import com.etendoerp.go.usageevents.UsageEvent;
import com.etendoerp.go.usageevents.UsageEventTypes;

/**
 * ETP-6557 — thumbs up/down on an assistant reply of the agent chat.
 *
 * <p>{@code POST /sws/agent-chat/conversations/{conversationId}/messages/{messageId}/rating} with
 * {@code {"rating":"up"|"down","comment":string|null,"target":"agent-chat"|"page-help"}}:</p>
 * <ul>
 *   <li>the conversation must be the caller's (404 otherwise, like every agent-chat route), and the
 *       message an {@code ASSISTANT} message of it, addressed by its {@code EXTERNAL_ID} (404);</li>
 *   <li>a comment is accepted only with {@code down}, at most {@value #MAX_COMMENT} characters
 *       (400 otherwise);</li>
 *   <li>{@code {"rating":{"value","comment","ratedAt"}}} is merged into the message's
 *       {@code METADATA}; rating again replaces it;</li>
 *   <li>a {@value UsageEventTypes#AI_AGENT_FEEDBACK} usage event is built with the rating and the
 *       message id — <b>never the comment</b>, which stays with the conversation.</li>
 * </ul>
 *
 * <p>Also enriches the messages the history endpoint returns with their {@code external_id} and
 * stored {@code rating}, so a reloaded conversation shows its thumbs.</p>
 */
final class AgentChatMessageRatings {

  private static final Logger log = LogManager.getLogger(AgentChatMessageRatings.class);

  /** Last path segment of the rating route. */
  static final String RATING = "rating";

  static final String MESSAGE_NOT_FOUND = "Message not found";
  static final int MAX_COMMENT = 1000;

  static final String UP = "up";
  static final String DOWN = "down";
  static final String TARGET_AGENT_CHAT = "agent-chat";
  static final String TARGET_PAGE_HELP = "page-help";

  private static final String KEY_RATING = "rating";
  private static final String KEY_COMMENT = "comment";
  private static final String KEY_TARGET = "target";
  private static final String KEY_VALUE = "value";
  private static final String KEY_RATED_AT = "ratedAt";
  private static final String KEY_EXTERNAL_ID = "external_id";
  private static final String KEY_ID = "id";
  private static final String ACTION_RATE = "rate";
  private static final String PROP_MESSAGE_ID = "messageId";

  private AgentChatMessageRatings() {
  }

  /**
   * A validated rating request.
   *
   * @param value   {@value #UP} or {@value #DOWN}
   * @param comment the comment of a thumbs down, or null
   * @param target  {@value #TARGET_AGENT_CHAT} or {@value #TARGET_PAGE_HELP}
   */
  record Rating(String value, String comment, String target) {
  }

  /**
   * What a rating answers and records.
   *
   * @param response the JSON answered to the caller, {@code {"rating":"up"|"down"}}
   * @param event    the usage event to submit once the rating is committed
   */
  record Outcome(JSONObject response, UsageEvent event) {
  }

  /**
   * Whether the path is the rating route:
   * {@code conversations/{conversationId}/messages/{messageId}/rating}.
   *
   * @param parts the path segments after {@code /sws/agent-chat}
   * @return true for the rating route
   */
  static boolean isRatingPath(String[] parts) {
    return parts != null && parts.length == 5 && "conversations".equals(parts[0])
        && "messages".equals(parts[2]) && RATING.equals(parts[4]);
  }

  /**
   * Validates a rating body.
   *
   * @param body the request body
   * @return the rating
   * @throws OBException with a 400-worthy message when the body breaks a rule
   */
  static Rating parse(JSONObject body) {
    String value = text(body, KEY_RATING);
    if (!UP.equals(value) && !DOWN.equals(value)) {
      throw new OBException("rating must be 'up' or 'down'");
    }
    String target = text(body, KEY_TARGET);
    if (!TARGET_AGENT_CHAT.equals(target) && !TARGET_PAGE_HELP.equals(target)) {
      throw new OBException("target must be 'agent-chat' or 'page-help'");
    }
    String comment = StringUtils.trimToNull(text(body, KEY_COMMENT));
    if (comment != null && !DOWN.equals(value)) {
      throw new OBException("comment is only accepted with rating 'down'");
    }
    if (comment != null && comment.length() > MAX_COMMENT) {
      throw new OBException("comment is too long (max " + MAX_COMMENT + ")");
    }
    return new Rating(value, comment, target);
  }

  /**
   * Rates an assistant message of one of the caller's conversations and builds its usage event.
   * Runs in the caller's transaction; the servlet commits it and only then submits the event.
   *
   * @param conversationId the conversation's external id (its primary key is accepted too)
   * @param messageId      the message's external id
   * @param body           the request body
   * @return the response and the event
   * @throws JSONException when the metadata cannot be serialized
   * @throws OBException   400 for an invalid body, 404 for a foreign or missing conversation or
   *                       message
   */
  static Outcome rate(String conversationId, String messageId, JSONObject body)
      throws JSONException {
    Rating rating = parse(body);
    Conversation conversation = ConversationWriteUtils.requireOwnedConversation(conversationId);
    Message message = findAssistantMessage(conversation, messageId);
    message.setMetadata(mergeRating(message.getMetadata(), rating, Instant.now()));
    OBDal.getInstance().save(message);
    UsageEvent event = feedbackEvent(conversationId, messageId, rating).fromContext().build();
    return new Outcome(new JSONObject().put(KEY_RATING, rating.value()), event);
  }

  private static Message findAssistantMessage(Conversation conversation, String messageId) {
    if (StringUtils.isBlank(messageId)) {
      throw new OBException(MESSAGE_NOT_FOUND);
    }
    OBCriteria<Message> criteria = OBDal.getInstance().createCriteria(Message.class);
    criteria.add(Restrictions.eq(Message.PROPERTY_CONVERSATION, conversation));
    criteria.add(Restrictions.eq(Message.PROPERTY_EXTERNALID, messageId));
    criteria.add(Restrictions.eq(Message.PROPERTY_ROLE, CopilotConstants.MESSAGE_ASSISTANT));
    criteria.setMaxResults(1);
    Message message = (Message) criteria.uniqueResult();
    if (message == null) {
      throw new OBException(MESSAGE_NOT_FOUND);
    }
    return message;
  }

  /**
   * The message metadata with {@code rating} set to this rating, every other key kept. A stored
   * value that is not a JSON object is replaced, never failed on.
   *
   * @param metadata the stored {@code METADATA}, possibly null
   * @param rating   the rating
   * @param ratedAt  when it was rated
   * @return the merged JSON text
   * @throws JSONException when the result cannot be serialized
   */
  static String mergeRating(String metadata, Rating rating, Instant ratedAt) throws JSONException {
    JSONObject merged = parseObject(metadata);
    JSONObject stored = new JSONObject()
        .put(KEY_VALUE, rating.value())
        .put(KEY_COMMENT, rating.comment() != null ? rating.comment() : JSONObject.NULL)
        .put(KEY_RATED_AT, ratedAt.toString());
    merged.put(KEY_RATING, stored);
    return merged.toString();
  }

  /**
   * The {@value UsageEventTypes#AI_AGENT_FEEDBACK} event of a rating, without its who-columns.
   * Carries the rating and the message id only: the comment is free text and never leaves the
   * conversation.
   */
  static UsageEvent.Builder feedbackEvent(String conversationId, String messageId, Rating rating) {
    return UsageEvent.builder()
        .eventType(UsageEventTypes.AI_AGENT_FEEDBACK)
        .source(UsageEvent.SOURCE_BACKEND)
        .sessionKey(conversationId)
        .target(rating.target())
        .action(ACTION_RATE)
        .outcome(rating.value())
        .property(PROP_MESSAGE_ID, messageId);
  }

  /**
   * Adds {@code external_id} ({@code ETCOP_MESSAGE.EXTERNAL_ID}) and {@code rating}
   * ({@code {value, comment}} from {@code METADATA.rating}) to each message of a history answer;
   * both are JSON null when the message has none.
   *
   * @param messages the messages as {@code ConversationUtils.getConversationMessages} answers them
   * @param stored   the conversation's stored messages
   * @return {@code messages}, enriched in place
   */
  static JSONArray withRatings(JSONArray messages, List<Message> stored) {
    Map<String, Message> byId = new HashMap<>();
    if (stored != null) {
      for (Message message : stored) {
        byId.put(message.getId(), message);
      }
    }
    for (int i = 0; i < messages.length(); i++) {
      JSONObject json = messages.optJSONObject(i);
      Message message = json != null ? byId.get(json.optString(KEY_ID, null)) : null;
      if (message != null) {
        enrich(json, message);
      }
    }
    return messages;
  }

  private static void enrich(JSONObject json, Message message) {
    try {
      String externalId = message.getExternalID();
      json.put(KEY_EXTERNAL_ID, externalId != null ? externalId : JSONObject.NULL);
      JSONObject rating = parseObject(message.getMetadata()).optJSONObject(KEY_RATING);
      if (rating != null && rating.has(KEY_VALUE)) {
        Object comment = rating.opt(KEY_COMMENT);
        json.put(KEY_RATING, new JSONObject()
            .put(KEY_VALUE, rating.optString(KEY_VALUE))
            .put(KEY_COMMENT, comment instanceof String ? comment : JSONObject.NULL));
      } else {
        json.put(KEY_RATING, JSONObject.NULL);
      }
    } catch (JSONException e) {
      log.debug("Could not add the rating of message {} to the history.", message.getId(), e);
    }
  }

  private static JSONObject parseObject(String text) {
    if (StringUtils.isBlank(text)) {
      return new JSONObject();
    }
    try {
      return new JSONObject(text);
    } catch (JSONException e) {
      return new JSONObject();
    }
  }

  /** String value of a key, or null when absent or JSON null. */
  private static String text(JSONObject json, String key) {
    return json != null && json.has(key) && !json.isNull(key) ? json.optString(key, null) : null;
  }
}
