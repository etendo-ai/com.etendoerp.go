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

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import com.etendoerp.go.attributes.CustomFieldsFlag;
import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;

/**
 * The product features the user already has (flag {@code support-user-features}, Epic ETP-3504, 12-15). The
 * roadmap board says "in progress" or "beta" for features that are already switched on for the account, and the
 * agent cannot see product flags. Here the core, which can, answers two things:
 * <ul>
 *   <li>{@link #list}: the state, for the caller's account and tenant, of every PRODUCT flag
 *       ({@code product-features.json}: key, a plain Spanish title, the Jira keys). The flags are evaluated
 *       per account through {@link GoFeatureFlags}, except {@code custom-fields}, which {@link CustomFieldsFlag}
 *       answers for the tenant owner, as in the app. Support, Copilot, provisioning, billing,
 *       kill-switch and MCP-tooling flags are never listed (see the {@code internalPrefixes} rule of that file);
 *       nothing else leaves: no emails, no internals.</li>
 *   <li>{@link #annotate}: the roadmap items matched to a flag, with the flag and whether it is on for the user.
 *       First by Jira key (a key such as "ETP-5908" in the title or the description that is the flag's
 *       {@code jira} or one of its {@code alsoJira}); with no key match, by name: the item title has to cover
 *       the whole flag title (the roadmap matcher, key words and concepts included) and the flag title most of
 *       it, so "Pagos en el portal" is not "Portal del cliente". Two flags for one item is no match.</li>
 * </ul>
 * Never throws: any failure reads as an empty list or an item left alone.
 */
final class SupportUserFeatures {

  private static final Logger log = LogManager.getLogger(SupportUserFeatures.class);

  static final String RESOURCE = "product-features.json";

  /** A Jira key as it appears in a roadmap title or body: "(ETP-5908)", "ETP-6148:". */
  private static final Pattern JIRA_KEY = Pattern.compile("\\b([A-Z][A-Z0-9]{1,9}-\\d+)\\b");

  /** One product flag of the catalogue. */
  static final class Feature {
    final String key;
    final String title;
    final String jira;
    final Set<String> keys = new LinkedHashSet<>();
    final SupportRoadmapMatcher.Topic topic;

    Feature(String key, String title, String jira, List<String> alsoJira) {
      this.key = key;
      this.title = title;
      this.jira = jira;
      if (jira != null && !jira.isEmpty()) {
        keys.add(jira);
      }
      keys.addAll(alsoJira);
      this.topic = SupportRoadmapMatcher.parse(title);
    }
  }

  /** The flag state of one account: swappable so a test never needs the control plane. */
  interface Evaluator {
    /**
     * Whether a product flag is on for the account.
     *
     * @param flagKey the key of the flag
     * @return {@code true} when the flag is on
     */
    boolean enabled(String flagKey);
  }

  /** The catalogue and its internal-prefix rule; swappable for the tests. */
  static final class Catalog {
    final List<Feature> features;
    final List<String> internalPrefixes;

    Catalog(List<Feature> features, List<String> internalPrefixes) {
      this.features = Collections.unmodifiableList(features);
      this.internalPrefixes = Collections.unmodifiableList(internalPrefixes);
    }

    boolean isInternal(String key) {
      for (String prefix : internalPrefixes) {
        if (key.startsWith(prefix)) {
          return true;
        }
      }
      return false;
    }
  }

  static final AtomicReference<Catalog> catalog = new AtomicReference<>(loadResource());

  private SupportUserFeatures() {
  }

  static Catalog loadResource() {
    try (InputStream in = SupportUserFeatures.class.getResourceAsStream(RESOURCE)) {
      if (in == null) {
        log.warn("[USER_FEATURES] {} not found - no product features", RESOURCE);
        return new Catalog(new ArrayList<>(), new ArrayList<>());
      }
      return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (Exception e) {
      log.warn("[USER_FEATURES] could not read {}: {} - no product features", RESOURCE, e.toString());
      return new Catalog(new ArrayList<>(), new ArrayList<>());
    }
  }

  /** The catalogue of a JSON text; an internal key or a malformed entry is dropped with a warning. */
  static Catalog parse(String json) throws JSONException {
    JSONObject root = new JSONObject(json);
    List<String> prefixes = internalPrefixes(root);
    Catalog rules = new Catalog(new ArrayList<>(), prefixes);
    List<Feature> features = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    JSONArray array = root.optJSONArray("features");
    for (int i = 0; array != null && i < array.length(); i++) {
      Feature feature = parseFeature(array.optJSONObject(i), i, rules, seen);
      if (feature != null) {
        features.add(feature);
      }
    }
    return new Catalog(features, prefixes);
  }

  private static List<String> internalPrefixes(JSONObject root) {
    List<String> prefixes = new ArrayList<>();
    JSONArray p = root.optJSONArray("internalPrefixes");
    for (int i = 0; p != null && i < p.length(); i++) {
      String prefix = p.optString(i, "").trim();
      if (!prefix.isEmpty()) {
        prefixes.add(prefix);
      }
    }
    return prefixes;
  }

  /** One entry of the catalogue, or null (with a warning) when it is malformed, internal or a repeated key. */
  private static Feature parseFeature(JSONObject e, int index, Catalog rules, Set<String> seen) {
    String key = e == null ? "" : e.optString("key", "").trim();
    String title = e == null ? "" : e.optString("title", "").trim();
    if (key.isEmpty() || title.isEmpty() || rules.isInternal(key) || !seen.add(key)) {
      log.warn("[USER_FEATURES] entry {} dropped (key and title are required, internal and repeated keys are not listed)", index);
      return null;
    }
    List<String> also = new ArrayList<>();
    JSONArray a = e.optJSONArray("alsoJira");
    for (int j = 0; a != null && j < a.length(); j++) {
      also.add(a.optString(j, "").trim());
    }
    String jira = e.optString("jira", "").trim();
    return new Feature(key, title, jira.isEmpty() ? null : jira, also);
  }

  /** How the state of the flags of an account is read; swappable so a test never needs the control plane. */
  static final AtomicReference<BiFunction<String, String, Evaluator>> evaluators =
      new AtomicReference<>(SupportUserFeatures::appEvaluator);

  /** The state of the flags for one account and tenant. */
  static Evaluator forAccount(String accountEmail, String clientId) {
    return evaluators.get().apply(accountEmail, clientId);
  }

  /**
   * Per account: the account email as targeting key, the tenant as {@code clientId}. {@code custom-fields} is per
   * tenant (ETP-6882): {@link CustomFieldsFlag} answers it for the owner of the {@code OBContext} tenant, so the
   * evaluator must be used while that context is bound.
   */
  private static Evaluator appEvaluator(String accountEmail, String clientId) {
    FeatureFlagContext context = FeatureFlagContext.forAccount(accountEmail)
        .with(FeatureFlagContext.ATTRIBUTE_CLIENT_ID, clientId);
    return key -> GoFeatureFlags.FLAG_CUSTOM_FIELDS.equals(key)
        ? CustomFieldsFlag.isEnabled()
        : GoFeatureFlags.isEnabled(key, context);
  }

  private static boolean enabled(Evaluator evaluator, String key) {
    try {
      return evaluator.enabled(key);
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * The product flags and their state for the user: {@code [{key, enabled, jira?, title}]}, in the order of the
   * catalogue. Never null.
   */
  static JSONArray list(Evaluator evaluator) {
    JSONArray out = new JSONArray();
    try {
      for (Feature f : catalog.get().features) {
        JSONObject o = new JSONObject().put("key", f.key).put("enabled", enabled(evaluator, f.key));
        if (f.jira != null) {
          o.put("jira", f.jira);
        }
        out.put(o.put("title", f.title));
      }
    } catch (JSONException | RuntimeException e) {
      log.warn("[USER_FEATURES] listing failed: {}", e.toString());
    }
    return out;
  }

  // --- roadmap items <-> flags ---

  /** The Jira keys written in the texts, in order, without repeats. */
  static Set<String> jiraKeys(String... texts) {
    Set<String> keys = new LinkedHashSet<>();
    for (String text : texts) {
      Matcher m = JIRA_KEY.matcher(text == null ? "" : text);
      while (m.find()) {
        keys.add(m.group(1));
      }
    }
    return keys;
  }

  /**
   * The one flag a roadmap item is about, or null when unknown. By Jira key first; with no key that is a flag's, by
   * name. Two flags that fit are no match.
   */
  static Feature match(String title, String description) {
    Catalog c = catalog.get();
    List<Feature> byKey = featuresWithKey(c, jiraKeys(title, description));
    if (!byKey.isEmpty()) {
      return byKey.size() == 1 ? byKey.get(0) : null;
    }
    String name = JIRA_KEY.matcher(title == null ? "" : title).replaceAll(" ");
    SupportRoadmapMatcher.Topic itemTopic = SupportRoadmapMatcher.parse(name);
    Feature found = null;
    for (Feature f : c.features) {
      if (sameFeature(f, itemTopic, name)) {
        if (found != null) {
          return null;
        }
        found = f;
      }
    }
    return found;
  }

  /** The flags that go by any of the Jira keys. */
  private static List<Feature> featuresWithKey(Catalog c, Set<String> keys) {
    List<Feature> out = new ArrayList<>();
    for (Feature f : c.features) {
      if (!Collections.disjoint(f.keys, keys)) {
        out.add(f);
      }
    }
    return out;
  }

  /** The item title covers the whole flag title and the flag title most of the item's specific part. */
  private static boolean sameFeature(Feature f, SupportRoadmapMatcher.Topic itemTopic, String itemTitle) {
    SupportRoadmapMatcher.Score forward = SupportRoadmapMatcher.score(f.topic, itemTitle, "");
    if (forward.units == 0 || forward.specificUnits == 0 || forward.matched != forward.units) {
      return false;
    }
    SupportRoadmapMatcher.Score back = SupportRoadmapMatcher.score(itemTopic, f.title, "");
    return back.specificUnits == 0 || back.specificMatched * 3 >= back.specificUnits * 2;
  }

  /**
   * Adds {@code flag} and {@code enabledForUser} to each roadmap item (the {@code items} of
   * {@link SupportRoadmap#lookup}) that is matched to a product flag. The others are left as they are.
   */
  static void annotate(JSONArray items, Evaluator evaluator) {
    try {
      for (int i = 0; items != null && i < items.length(); i++) {
        JSONObject item = items.optJSONObject(i);
        if (item == null) {
          continue;
        }
        Feature f = match(item.optString("titulo", ""), item.optString("descripcion", ""));
        if (f != null) {
          item.put("flag", f.key).put("enabledForUser", enabled(evaluator, f.key));
        }
      }
    } catch (JSONException | RuntimeException e) {
      log.warn("[USER_FEATURES] matching roadmap items failed: {}", e.toString());
    }
  }
}
