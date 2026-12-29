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

package com.etendoerp.go.schemaforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.codehaus.jettison.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.openbravo.erpCommon.utility.OBMessageUtils;

import com.etendoerp.go.schemaforge.util.NeoDateFormat;
import com.etendoerp.go.schemaforge.util.NeoLanguage;

/**
 * The texts of the invoice inbox upload: the {@code AD_MESSAGE} translation with the English
 * fallback, placeholder replacement, and the neutralization of user-supplied values (file names
 * can carry the {@code @} delimiter).
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxMessages
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxPaymentTerms
 */
class InvoiceInboxMessagesTest {

  private static final String EMPTY_FILE_DEFAULT = "'@fileName@' is empty.";

  @Test
  void anAdMessageTextWinsOverTheEnglishDefaultAndItsPlaceholdersAreFilled() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      utils.when(() -> OBMessageUtils.messageBD(InvoiceInboxMessages.EMPTY_FILE))
          .thenReturn("El archivo '@fileName@' esta vacio.");

      assertEquals("El archivo 'a.pdf' esta vacio.", InvoiceInboxMessages.emptyFile("a.pdf"));
    }
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = { "   ", InvoiceInboxMessages.EMPTY_FILE })
  void aMissingBlankOrEchoedKeyFallsBackToTheEnglishText(String fromAd) {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      utils.when(() -> OBMessageUtils.messageBD(InvoiceInboxMessages.EMPTY_FILE))
          .thenReturn(fromAd);

      assertEquals("'a.pdf' is empty.", InvoiceInboxMessages.emptyFile("a.pdf"));
    }
  }

  @Test
  void aFailingMessageLookupFallsBackToTheEnglishTextWithoutThrowing() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      utils.when(() -> OBMessageUtils.messageBD(InvoiceInboxMessages.STORE_FAILED))
          .thenThrow(new IllegalStateException("no session"));

      assertEquals("'a.pdf' could not be stored. Try again.",
          InvoiceInboxMessages.storeFailed("a.pdf"));
    }
  }

  @Test
  void everyKeyHasAnEnglishDefaultSoAnAnswerIsNeverABareKey() {
    String[] keys = { InvoiceInboxMessages.DISABLED, InvoiceInboxMessages.NOT_MULTIPART,
        InvoiceInboxMessages.NO_FILES, InvoiceInboxMessages.TOO_MANY_FILES,
        InvoiceInboxMessages.REQUEST_TOO_LARGE, InvoiceInboxMessages.UNSUPPORTED_TYPE,
        InvoiceInboxMessages.EMPTY_FILE, InvoiceInboxMessages.STORE_FAILED,
        InvoiceInboxMessages.ORG_NOT_ALLOWED, InvoiceInboxMessages.NOT_FOUND,
        InvoiceInboxMessages.NOT_DISCARDABLE, InvoiceInboxMessages.DISCARD_ORG_NOT_ALLOWED,
        InvoiceInboxMessages.PROCESSING };
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      for (String key : keys) {
        utils.when(() -> OBMessageUtils.messageBD(key)).thenReturn(key);

        String text = InvoiceInboxMessages.text(key);

        assertFalse(text == null || text.isBlank() || text.equals(key), key);
      }
    }
  }

  @Test
  void severalPlaceholdersAreReplacedFromTheAlternatingNameValueArguments() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      utils.when(() -> OBMessageUtils.messageBD(InvoiceInboxMessages.TOO_MANY_FILES))
          .thenReturn("Sent @count@, maximum @max@.");

      assertEquals("Sent 21, maximum 20.",
          InvoiceInboxMessages.text(InvoiceInboxMessages.TOO_MANY_FILES, "count", "21", "max", "20"));
    }
  }

  @Test
  void aNullValueReplacesItsPlaceholderWithNothing() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      utils.when(() -> OBMessageUtils.messageBD(InvoiceInboxMessages.EMPTY_FILE))
          .thenReturn(EMPTY_FILE_DEFAULT);

      assertEquals("'' is empty.", InvoiceInboxMessages.emptyFile(null));
    }
  }

  @Test
  void anAtSignInAValueIsNeutralizedAndNeverReadAsAMessageToken() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      utils.when(() -> OBMessageUtils.messageBD(InvoiceInboxMessages.UNSUPPORTED_TYPE))
          .thenReturn("");

      String text = InvoiceInboxMessages.unsupportedType("@ETGO_X@.exe");

      assertTrue(text.contains("＠ETGO_X＠.exe"), text);
      assertFalse(text.contains("@ETGO_X@"), text);
    }
  }

  @Test
  void aValueThatLooksLikeAnotherPlaceholderIsNotSubstitutedAgain() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      utils.when(() -> OBMessageUtils.messageBD(InvoiceInboxMessages.TOO_MANY_FILES))
          .thenReturn("Sent @count@, maximum @max@.");

      // count is replaced first: its value carries "@max@" and must not become "20".
      assertEquals("Sent ＠max＠, maximum 20.",
          InvoiceInboxMessages.text(InvoiceInboxMessages.TOO_MANY_FILES, "count", "@max@", "max", "20"));
      // And the other order: max is replaced first, then count's value is only neutralized.
      assertEquals("Sent ＠max＠, maximum 20.",
          InvoiceInboxMessages.text(InvoiceInboxMessages.TOO_MANY_FILES, "max", "20", "count", "@max@"));
    }
  }

  @Test
  void neutralizeReplacesEveryAtSignWithTheFullWidthOneAndToleratesNull() {
    assertEquals("＠a＠b＠", InvoiceInboxMessages.neutralize("@a@b@"));
    assertEquals("", InvoiceInboxMessages.neutralize(null));
    assertEquals("plain.pdf", InvoiceInboxMessages.neutralize("plain.pdf"));
  }

  // ---------------------------------------------------------------- ETP-6049 discard keys

  @Test
  void theDiscardKeysAnswerWithTheirEnglishDefaultsWhenThereIsNoAdRow() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      assertEquals("The document was not found.",
          InvoiceInboxMessages.text(InvoiceInboxMessages.NOT_FOUND));
      assertEquals("The document belongs to an organization you cannot write to.",
          InvoiceInboxMessages.text(InvoiceInboxMessages.DISCARD_ORG_NOT_ALLOWED));
    }
  }

  // ---------------------------------------------------------------- ETP-6843 exists keys

  @Test
  void theVendorAndProductExistsMessagesAnswerWithTheirEnglishDefaultsAndNoPlaceholder() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      String vendor = InvoiceInboxMessages.text(InvoiceInboxMessages.VENDOR_EXISTS);
      String product = InvoiceInboxMessages.text(InvoiceInboxMessages.PRODUCT_EXISTS);

      assertEquals("ETGO_InvoiceInboxVendorExists", InvoiceInboxMessages.VENDOR_EXISTS);
      assertEquals("ETGO_InvoiceInboxProductExists", InvoiceInboxMessages.PRODUCT_EXISTS);
      assertTrue(vendor.contains("vendor") && vendor.contains("confirm again"), vendor);
      assertTrue(product.contains("product") && product.contains("confirm again"), product);
      assertFalse(vendor.contains("@") || product.contains("@"));
    }
  }

  @Test
  void theLinkedVendorAddressMessagesAnswerWithTheirEnglishDefaultsAndNoPlaceholder() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      String notBillTo = InvoiceInboxMessages.text(InvoiceInboxMessages.VENDOR_ADDRESS_NOT_BILL_TO);
      String notEditable = InvoiceInboxMessages.text(InvoiceInboxMessages.ADDRESS_NOT_EDITABLE);

      assertEquals("ETGO_InvoiceInboxVendorAddressNotBillTo",
          InvoiceInboxMessages.VENDOR_ADDRESS_NOT_BILL_TO);
      assertEquals("ETGO_InvoiceInboxAddressNotEditable", InvoiceInboxMessages.ADDRESS_NOT_EDITABLE);
      assertTrue(notBillTo.contains("invoice address") && notBillTo.contains("confirm again"), notBillTo);
      assertTrue(notEditable.contains("linked vendor"), notEditable);
      assertFalse(notBillTo.contains("@") || notEditable.contains("@"));
    }
  }

  @Test
  void theMessagesOfThisTicketHaveASpanishHint() throws Exception {
    // the source file: the copy on the classpath is only refreshed by a build of the module
    java.nio.file.Path source = java.nio.file.Path.of("modules/com.etendoerp.go/src/com/etendoerp/go"
        + "/schemaforge/messages/neo_hints_es.properties");
    org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.exists(source),
        "run from the Etendo root");
    java.util.Properties hints = new java.util.Properties();
    try (java.io.Reader in = java.nio.file.Files.newBufferedReader(source,
        java.nio.charset.StandardCharsets.UTF_8)) {
      hints.load(in);
    }
    for (String key : new String[] { InvoiceInboxMessages.VENDOR_EXISTS,
        InvoiceInboxMessages.PRODUCT_EXISTS, InvoiceInboxMessages.VENDOR_ADDRESS_NOT_BILL_TO,
        InvoiceInboxMessages.ADDRESS_NOT_EDITABLE, InvoiceInboxMessages.VENDOR_ADDRESS_TOO_LONG }) {
      String text = hints.getProperty(key);
      assertTrue(text != null && !text.isBlank(), key + " has a Spanish hint");
      assertFalse(text.contains("@") || text.contains("{"), key + " has no placeholder: " + text);
    }
  }

  @Test
  void theAddressTooLongMessageNamesTheFieldsToShorten() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      String text = InvoiceInboxMessages.text(InvoiceInboxMessages.VENDOR_ADDRESS_TOO_LONG);

      assertEquals("ETGO_InvoiceInboxVendorAddressTooLong", InvoiceInboxMessages.VENDOR_ADDRESS_TOO_LONG);
      assertTrue(text.contains("too long") && text.contains("street") && text.contains("building name")
          && text.contains("confirm again"), text);
      assertFalse(text.contains("@"), text);
    }
  }

  @Test
  void notDiscardableCarriesTheCurrentStatus() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class)) {
      String text = InvoiceInboxMessages.text(InvoiceInboxMessages.NOT_DISCARDABLE,
          "status", "CONFIRMED");

      assertTrue(text.contains("CONFIRMED"), text);
      assertFalse(text.contains("@status@"), text);
    }
  }

  @Test
  void theDefaultTableHasAnEntryForEveryKeyConstant() throws Exception {
    Field table = InvoiceInboxMessages.class.getDeclaredField("DEFAULTS");
    table.setAccessible(true);
    Map<?, ?> defaults = (Map<?, ?>) table.get(null);
    Set<Object> keys = new HashSet<>();
    for (Field f : InvoiceInboxMessages.class.getDeclaredFields()) {
      if (Modifier.isStatic(f.getModifiers()) && f.getType() == String.class
          && f.getName().equals(f.getName().toUpperCase())) {
        f.setAccessible(true);
        Object key = f.get(null);
        if (String.valueOf(key).startsWith("ETGO_InvoiceInbox")) {
          keys.add(key);
        }
      }
    }

    assertEquals(64, defaults.size());
    assertEquals(64, keys.size());
    assertEquals(keys, defaults.keySet());
  }

  @Test
  void theConfirmMessagesReplaceTheirPlaceholdersAndNeutralizeTheDelimiter() {
    try (org.mockito.MockedStatic<org.openbravo.erpCommon.utility.OBMessageUtils> messages =
        org.mockito.Mockito.mockStatic(org.openbravo.erpCommon.utility.OBMessageUtils.class)) {
      String failed = InvoiceInboxMessages.text(InvoiceInboxMessages.CONFIRM_FAILED, "reason",
          "line 2: x@y");
      String notConfirmable = InvoiceInboxMessages.text(InvoiceInboxMessages.NOT_CONFIRMABLE,
          "status", "DISCARDED");
      String totals = InvoiceInboxMessages.text(InvoiceInboxMessages.CONFIRM_TOTAL_MISMATCH,
          "invoice", "121.02", "document", "121.00");

      assertEquals("The invoice could not be created: line 2: x\uFF20y", failed);
      assertEquals(true, notConfirmable.contains("DISCARDED"), notConfirmable);
      assertEquals(true, totals.contains("121.02") && totals.contains("121.00"), totals);
      assertEquals(false, failed.contains("@reason@"));
    }
  }

  private static final String[] PAYMENT_KEYS = { InvoiceInboxMessages.CONFIRM_PAYMENT_TERM_MISMATCH,
      InvoiceInboxMessages.DUE_DATE_UNREACHABLE, InvoiceInboxMessages.PAYMENT_TERM_INSTALLMENTS,
      InvoiceInboxMessages.PAYMENT_TERM_OUT_OF_ORG, InvoiceInboxMessages.PAYMENT_NOTE_MIXED,
      InvoiceInboxMessages.PAYMENT_NOTE_EARLIEST, InvoiceInboxMessages.PAYMENT_NOTE_APPLIED };

  @Test
  void aSpanishRequestGetsTheCatalogTextOfThePaymentTermMessagesEvenWhenTheAdRowIsEnglish() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class);
        MockedStatic<NeoLanguage> lang = mockStatic(NeoLanguage.class)) {
      lang.when(NeoLanguage::requestCode).thenReturn("es_ES");
      utils.when(() -> OBMessageUtils.messageBD(InvoiceInboxMessages.PAYMENT_NOTE_MIXED))
          .thenReturn("The document shows multiple due dates. The inbox supports one due date.");

      assertEquals("El documento indica varios vencimientos. La bandeja admite un \u00fanico "
          + "vencimiento.", InvoiceInboxMessages.text(InvoiceInboxMessages.PAYMENT_NOTE_MIXED));
      assertEquals("Vencimiento m\u00e1s pr\u00f3ximo: 10/12/2026.",
          InvoiceInboxMessages.text(InvoiceInboxMessages.PAYMENT_NOTE_EARLIEST, "date",
              "10/12/2026"));
    }
  }

  @Test
  void anEnglishRequestKeepsTheAdMessageText() {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class);
        MockedStatic<NeoLanguage> lang = mockStatic(NeoLanguage.class)) {
      lang.when(NeoLanguage::requestCode).thenReturn("en_US");
      utils.when(() -> OBMessageUtils.messageBD(InvoiceInboxMessages.PAYMENT_NOTE_APPLIED))
          .thenReturn("Due date used: @date@.");

      assertEquals("Due date used: 10/12/2026.", InvoiceInboxMessages.text(
          InvoiceInboxMessages.PAYMENT_NOTE_APPLIED, "date", "10/12/2026"));
    }
  }

  @Test
  void theSpanishCatalogCarriesTheSamePlaceholdersAsTheEnglishDefaultOfEveryPaymentTermKey() {
    Pattern token = Pattern.compile("@\\w+@");
    for (String key : PAYMENT_KEYS) {
      String spanish = NeoHints.catalogText(key, "es_ES");
      String english;
      try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class);
          MockedStatic<NeoLanguage> lang = mockStatic(NeoLanguage.class)) {
        lang.when(NeoLanguage::requestCode).thenReturn("en_US");
        utils.when(() -> OBMessageUtils.messageBD(key)).thenReturn(key);
        english = InvoiceInboxMessages.text(key);
      }

      assertFalse(spanish == null || spanish.isBlank(), key);
      assertEquals(tokens(token, english), tokens(token, spanish), key);
    }
  }

  // ---------------------------------------------------------------- the request language (D18)

  private static final String MIXED_ES = "El documento indica varios vencimientos. La bandeja admite "
      + "un \u00fanico vencimiento.";
  private static final String MIXED_EN = "The document shows multiple due dates. The inbox supports "
      + "one due date.";

  /** The text of the "mixed schedule" message when the request language is {@code request} and the session's {@code current}. */
  private static String mixedNoteIn(String request, String current) {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class);
        MockedStatic<NeoLanguage> lang = mockStatic(NeoLanguage.class)) {
      lang.when(NeoLanguage::requestCode).thenReturn(request);
      lang.when(NeoLanguage::currentCode).thenReturn(current);
      return InvoiceInboxMessages.text(InvoiceInboxMessages.PAYMENT_NOTE_MIXED);
    }
  }

  @Test
  void aMissingRequestLanguageFallsBackToTheLanguageOfTheSession() {
    assertEquals(MIXED_ES, mixedNoteIn(null, "es_ES"));
    assertEquals(MIXED_EN, mixedNoteIn(null, "en_US"));
  }

  @Test
  void theRequestLanguageWinsOverTheLanguageOfTheSession() {
    assertEquals(MIXED_ES, mixedNoteIn("es_ES", "en_US"));
    assertEquals(MIXED_EN, mixedNoteIn("en_US", "es_ES"));
  }

  @Test
  void aRegionalSpanishVariantResolvesToTheSpanishCatalog() {
    assertEquals(MIXED_ES, mixedNoteIn("es_AR", null));
    assertEquals(MIXED_ES, mixedNoteIn("es_MX", null));
    assertEquals(MIXED_ES, mixedNoteIn("es", null));
  }

  @Test
  void noLanguageAtAllOrOneWithoutACatalogAnswersTheEnglishDefault() {
    assertEquals(MIXED_EN, mixedNoteIn(null, null));
    assertEquals(MIXED_EN, mixedNoteIn("fr_FR", null));
    assertEquals(MIXED_EN, mixedNoteIn("", null));
  }

  // ---------------------------------------------------------------- the mixed schedule note

  private static JSONObject mixedHeader(Object printedDueDate, String dueDate) throws Exception {
    JSONObject header = new JSONObject().put("mixedPaymentSchedule", true);
    if (printedDueDate != null) {
      header.put("printedDueDate", printedDueDate);
    }
    return header.put("dueDate", dueDate);
  }

  private static String noteOf(JSONObject header, String language) {
    return noteOf(header, language, "dd/MM/yyyy");
  }

  /** The note with the instance's {@code dateFormat.java} set to {@code uiPattern} (D26). */
  private static String noteOf(JSONObject header, String language, String uiPattern) {
    try (MockedStatic<OBMessageUtils> utils = mockStatic(OBMessageUtils.class);
        MockedStatic<NeoLanguage> lang = mockStatic(NeoLanguage.class)) {
      lang.when(NeoLanguage::requestCode).thenReturn(language);
      setUiPattern(uiPattern);
      try {
        return InvoiceInboxPaymentTerms.mixedScheduleNote(header);
      } finally {
        setUiPattern(null);
      }
    }
  }

  /** {@code NeoDateFormat} memoizes the pattern: set (or clear) it the way its own test does. */
  private static void setUiPattern(String pattern) {
    try {
      Field cache = NeoDateFormat.class.getDeclaredField("cachedUiDatePattern");
      cache.setAccessible(true);
      cache.set(null, pattern);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aScheduleThatIsNotMixedHasNoNote() throws Exception {
    assertEquals("", noteOf(new JSONObject().put("dueDate", "2026-11-23"), "en_US"));
    assertEquals("", noteOf(new JSONObject().put("mixedPaymentSchedule", false)
        .put("printedDueDate", "2026-11-20").put("dueDate", "2026-11-23"), "en_US"));
  }

  @Test
  void aMixedScheduleWithAPrintedDateNamesTheEarliestAndTheAppliedDate() throws Exception {
    assertEquals(MIXED_EN + " Earliest due date: 20/11/2026. Applied due date: 23/11/2026.",
        noteOf(mixedHeader("2026-11-20", "2026-11-23"), "en_US"));
  }

  @Test
  void theNoteDatesFollowTheInstancesConfiguredDisplayFormatNotIso() throws Exception {
    JSONObject header = mixedHeader("2026-12-03", "2026-12-03");

    assertEquals(MIXED_EN + " Earliest due date: 03-12-2026. Applied due date: 03-12-2026.",
        noteOf(header, "en_US", "dd-MM-yyyy"));
    assertEquals(MIXED_EN + " Earliest due date: 12/03/2026. Applied due date: 12/03/2026.",
        noteOf(header, "en_US", "MM/dd/yyyy"));
    assertFalse(noteOf(header, "en_US", "dd-MM-yyyy").contains("2026-12-03"));
  }

  @Test
  void aMixedScheduleWithoutAPrintedDateHasNoEarliestSentence() throws Exception {
    String expected = MIXED_EN + " Applied due date: 23/11/2026.";

    assertEquals(expected, noteOf(mixedHeader(null, "2026-11-23"), "en_US"), "absent");
    assertEquals(expected, noteOf(mixedHeader(JSONObject.NULL, "2026-11-23"), "en_US"),
        "JSON null");
    assertEquals(expected, noteOf(mixedHeader("soon", "2026-11-23"), "en_US"), "not a date");
  }

  @Test
  void theNoteFollowsTheRequestLanguage() throws Exception {
    assertEquals(MIXED_ES + " Vencimiento m\u00e1s pr\u00f3ximo: 20/11/2026. Vencimiento "
        + "aplicado: 23/11/2026.", noteOf(mixedHeader("2026-11-20", "2026-11-23"), "es_AR"));
  }

  private static Set<String> tokens(Pattern token, String text) {
    Set<String> found = new HashSet<>();
    Matcher matcher = token.matcher(text);
    while (matcher.find()) {
      found.add(matcher.group());
    }
    return found;
  }
}
