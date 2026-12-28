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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;

/**
 * Epic ETP-3504 (11-26): the unified help and support flags, evaluated only in the core.
 *
 * @covers com.etendoerp.go.support.SupportFeatureFlags
 */
class SupportFeatureFlagsTest {

  @Test
  @DisplayName("Every flag off: old behaviour everywhere")
  void defaultsAreOff() throws Exception {
    // Mocked so the result does not depend on the local Openbravo.properties of whoever runs it.
    try (MockedStatic<GoFeatureFlags> ignored = mockStatic(GoFeatureFlags.class)) {
      assertFalse(SupportFeatureFlags.unifiedSupportCopilot("a@b.c", "C1"));
      assertFalse(SupportFeatureFlags.copilotNativeSupport("a@b.c", "C1"));
      JSONObject flags = SupportFeatureFlags.valeriaFlags("a@b.c", "C1");
      assertEquals(false, flags.getBoolean(GoFeatureFlags.FLAG_SUPPORT_TICKET_ON_ESCALATION_ONLY));
      assertEquals(false, flags.getBoolean(GoFeatureFlags.FLAG_SUPPORT_DIRECT_ESCALATION));
      assertEquals(false, flags.getBoolean(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT));
    }
  }

  @Test
  @DisplayName("Each flag is evaluated on its own key, per account")
  void eachFlagOnItsOwnKey() throws Exception {
    try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_SUPPORT_DIRECT_ESCALATION),
          any(FeatureFlagContext.class))).thenReturn(true);
      JSONObject valeria = SupportFeatureFlags.valeriaFlags("a@b.c", "C1");
      assertEquals(true, valeria.getBoolean(GoFeatureFlags.FLAG_SUPPORT_DIRECT_ESCALATION));
      assertEquals(false, valeria.getBoolean(GoFeatureFlags.FLAG_SUPPORT_TICKET_ON_ESCALATION_ONLY));
      assertFalse(SupportFeatureFlags.unifiedSupportCopilot("a@b.c", "C1"));
      assertFalse(valeria.getBoolean(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT));
    }
  }

  @Test
  @DisplayName("Native support needs the unified help on as well: each alone reads off, both read on")
  void nativeSupportRequiresUnified() {
    try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_COPILOT_NATIVE_SUPPORT),
          any(FeatureFlagContext.class))).thenReturn(true);
      assertFalse(SupportFeatureFlags.copilotNativeSupport("a@b.c", "C1"), "native on, unified off");
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT),
          any(FeatureFlagContext.class))).thenReturn(true);
      assertTrue(SupportFeatureFlags.copilotNativeSupport("a@b.c", "C1"), "both on");
    }
    try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT),
          any(FeatureFlagContext.class))).thenReturn(true);
      assertFalse(SupportFeatureFlags.copilotNativeSupport("a@b.c", "C1"), "unified on, native off");
    }
  }
  @Test
  @DisplayName("The roadmap tool needs native support (and so unified) on as well: the flag alone reads off, all three read on")
  void roadmapToolRequiresNative() {
    try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
      assertFalse(SupportFeatureFlags.supportRoadmapTool("a@b.c", "C1"), "everything off is the default");
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_SUPPORT_ROADMAP_TOOL),
          any(FeatureFlagContext.class))).thenReturn(true);
      assertFalse(SupportFeatureFlags.supportRoadmapTool("a@b.c", "C1"), "roadmap on, native off");
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT),
          any(FeatureFlagContext.class))).thenReturn(true);
      assertFalse(SupportFeatureFlags.supportRoadmapTool("a@b.c", "C1"), "roadmap and unified on, native off");
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_COPILOT_NATIVE_SUPPORT),
          any(FeatureFlagContext.class))).thenReturn(true);
      assertTrue(SupportFeatureFlags.supportRoadmapTool("a@b.c", "C1"), "all three on");
    }
    try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT),
          any(FeatureFlagContext.class))).thenReturn(true);
      flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_COPILOT_NATIVE_SUPPORT),
          any(FeatureFlagContext.class))).thenReturn(true);
      assertFalse(SupportFeatureFlags.supportRoadmapTool("a@b.c", "C1"), "native on, roadmap off");
    }
  }

  @Test
  @DisplayName("Answer quality, turn logging, strong model, code search and user features each need native support on and their own flag; "
      + "everything off is the default")
  void newSupportFlagsRequireNativeAndTheirOwnFlag() {
    String[] keys = { GoFeatureFlags.FLAG_SUPPORT_ANSWER_QUALITY, GoFeatureFlags.FLAG_SUPPORT_TURN_LOGGING,
        GoFeatureFlags.FLAG_SUPPORT_STRONG_MODEL, GoFeatureFlags.FLAG_SUPPORT_CODE_SEARCH,
        GoFeatureFlags.FLAG_SUPPORT_JIRA_CREATE_VERIFY, GoFeatureFlags.FLAG_SUPPORT_USER_FEATURES };
    java.util.function.BiPredicate<String, String>[] reads = new java.util.function.BiPredicate[] {
        (java.util.function.BiPredicate<String, String>) SupportFeatureFlags::supportAnswerQuality,
        (java.util.function.BiPredicate<String, String>) SupportFeatureFlags::supportTurnLogging,
        (java.util.function.BiPredicate<String, String>) SupportFeatureFlags::supportStrongModel,
        (java.util.function.BiPredicate<String, String>) SupportFeatureFlags::supportCodeSearch,
        (java.util.function.BiPredicate<String, String>) SupportFeatureFlags::supportJiraCreateVerify,
        (java.util.function.BiPredicate<String, String>) SupportFeatureFlags::supportUserFeatures };
    for (int i = 0; i < keys.length; i++) {
      final String key = keys[i];
      try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
        assertFalse(reads[i].test("a@b.c", "C1"), key + ": everything off is the default");
        flags.when(() -> GoFeatureFlags.isEnabled(eq(key), any(FeatureFlagContext.class))).thenReturn(true);
        assertFalse(reads[i].test("a@b.c", "C1"), key + ": own flag on, native off");
        flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT),
            any(FeatureFlagContext.class))).thenReturn(true);
        flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_COPILOT_NATIVE_SUPPORT),
            any(FeatureFlagContext.class))).thenReturn(true);
        assertTrue(reads[i].test("a@b.c", "C1"), key + ": all three on");
      }
      try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
        flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT),
            any(FeatureFlagContext.class))).thenReturn(true);
        flags.when(() -> GoFeatureFlags.isEnabled(eq(GoFeatureFlags.FLAG_COPILOT_NATIVE_SUPPORT),
            any(FeatureFlagContext.class))).thenReturn(true);
        assertFalse(reads[i].test("a@b.c", "C1"), key + ": native on, own flag off");
      }
    }
  }

  @Test
  @DisplayName("Ticket follow-up needs native support, the roadmap tool and its own flag; off is the default")
  void ticketFollowupNeedsTheRoadmapTool() {
    String[] chain = { GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT, GoFeatureFlags.FLAG_COPILOT_NATIVE_SUPPORT,
        GoFeatureFlags.FLAG_SUPPORT_ROADMAP_TOOL, GoFeatureFlags.FLAG_SUPPORT_TICKET_FOLLOWUP };
    for (String missing : chain) {
      try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
        for (String key : chain) {
          flags.when(() -> GoFeatureFlags.isEnabled(eq(key), any(FeatureFlagContext.class)))
              .thenReturn(!key.equals(missing));
        }
        assertFalse(SupportFeatureFlags.supportTicketFollowup("a@b.c", "C1"), "off without " + missing);
      }
    }
    try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
      assertFalse(SupportFeatureFlags.supportTicketFollowup("a@b.c", "C1"), "everything off is the default");
      for (String key : chain) {
        flags.when(() -> GoFeatureFlags.isEnabled(eq(key), any(FeatureFlagContext.class))).thenReturn(true);
      }
      assertTrue(SupportFeatureFlags.supportTicketFollowup("a@b.c", "C1"), "all on");
    }
  }

  @Test
  @DisplayName("Human turns needs native support and its own flag, not the roadmap tool; off is the default")
  void humanTurnsNeedsNativeSupport() {
    String[] chain = { GoFeatureFlags.FLAG_UNIFIED_SUPPORT_COPILOT, GoFeatureFlags.FLAG_COPILOT_NATIVE_SUPPORT,
        GoFeatureFlags.FLAG_SUPPORT_HUMAN_TURNS };
    for (String missing : chain) {
      try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
        for (String key : chain) {
          flags.when(() -> GoFeatureFlags.isEnabled(eq(key), any(FeatureFlagContext.class)))
              .thenReturn(!key.equals(missing));
        }
        assertFalse(SupportFeatureFlags.supportHumanTurns("a@b.c", "C1"), "off without " + missing);
      }
    }
    try (MockedStatic<GoFeatureFlags> flags = mockStatic(GoFeatureFlags.class)) {
      assertFalse(SupportFeatureFlags.supportHumanTurns("a@b.c", "C1"), "everything off is the default");
      for (String key : chain) {
        flags.when(() -> GoFeatureFlags.isEnabled(eq(key), any(FeatureFlagContext.class))).thenReturn(true);
      }
      assertTrue(SupportFeatureFlags.supportHumanTurns("a@b.c", "C1"), "all on, without the roadmap tool");
    }
  }
}
