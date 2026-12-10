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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.mail.internet.AddressException;
import javax.mail.internet.InternetAddress;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

/** Metadata read from a trusted SES S3-action notification on the configured queue. */
record SesReceipt(String messageId, String objectKey, List<String> recipients, Verdict verdict) {
  enum Verdict {
    ACCEPTED, REJECTED_AUTHENTICATION, REJECTED_CONTENT, INDETERMINATE
  }

  static SesReceipt parse(String body, String bucket, String prefix) throws JSONException {
    JSONObject event = new JSONObject(body);
    if (!"Received".equals(event.getString("notificationType"))) {
      throw new JSONException("Expected an SES Received notification");
    }
    JSONObject mail = event.getJSONObject("mail");
    JSONObject receipt = event.getJSONObject("receipt");
    JSONObject action = receipt.getJSONObject("action");
    String id = mail.getString("messageId");
    String key = action.getString("objectKey");
    if (!isMessageId(id) || !"S3".equals(action.getString("type"))
        || !bucket.equals(action.getString("bucketName"))
        || !(key.equals(id) || key.equals(prefix + id))) {
      throw new JSONException("Unexpected SES object location");
    }
    JSONArray envelope = receipt.getJSONArray("recipients");
    List<String> addresses = new ArrayList<>(envelope.length());
    for (int i = 0; i < envelope.length(); i++) {
      String address = envelope.getString(i);
      if (domain(address) == null) {
        throw new JSONException("Invalid SES envelope recipient");
      }
      addresses.add(address.toLowerCase(Locale.ROOT));
    }
    if (addresses.isEmpty()) {
      throw new JSONException("Missing SES envelope recipients");
    }
    // The SES notification may report the bare message ID; the rule owns the storage prefix.
    return new SesReceipt(id, prefix + id, List.copyOf(addresses), evaluate(mail, receipt));
  }

  static boolean isMessageId(String value) {
    return value.matches("[A-Za-z0-9-]{1,128}");
  }

  private static Verdict evaluate(JSONObject mail, JSONObject receipt) {
    String spam = status(receipt, "spamVerdict");
    String virus = status(receipt, "virusVerdict");
    if ("FAIL".equals(spam) || "FAIL".equals(virus)) {
      return Verdict.REJECTED_CONTENT;
    }
    String dmarc = status(receipt, "dmarcVerdict");
    if ("FAIL".equals(dmarc)) {
      return Verdict.REJECTED_AUTHENTICATION;
    }
    if (!"PASS".equals(spam) || !"PASS".equals(virus)) {
      return Verdict.INDETERMINATE;
    }
    if ("PASS".equals(dmarc) || ("GRAY".equals(dmarc) && alignedSpf(mail, receipt))) {
      return Verdict.ACCEPTED;
    }
    return Verdict.INDETERMINATE;
  }

  private static boolean alignedSpf(JSONObject mail, JSONObject receipt) {
    JSONObject headers = mail.optJSONObject("commonHeaders");
    JSONArray from = headers == null ? null : headers.optJSONArray("from");
    if (!"PASS".equals(status(receipt, "spfVerdict")) || mail.optBoolean("headersTruncated", true)
        || from == null || from.length() != 1) {
      return false;
    }
    String source = domain(mail.optString("source"));
    try {
      InternetAddress[] parsed = InternetAddress.parse(from.optString(0), true);
      return source != null && parsed.length == 1 && !parsed[0].isGroup()
          && source.equals(domain(parsed[0].getAddress()));
    } catch (AddressException e) {
      return false;
    }
  }

  private static String domain(String address) {
    if (!address.matches("[^\\s<>@,;]+@[A-Za-z0-9-]++(?:\\.[A-Za-z0-9-]++)++")) {
      return null;
    }
    return address.substring(address.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
  }

  private static String status(JSONObject receipt, String key) {
    JSONObject verdict = receipt.optJSONObject(key);
    return verdict == null ? "" : verdict.optString("status");
  }
}
