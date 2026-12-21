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

package com.etendoerp.go.attributes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Date;
import java.util.regex.Pattern;

import org.openbravo.base.model.ModelProvider;

import com.etendoerp.go.schemaforge.data.ETGOAttrRecordValue;

/**
 * Pure type rules for window-scoped custom fields. Every refusal is a {@code neo_hints} message key: the event
 * handlers throw it as a {@code MessageKeyedException}, which NEO answers 422 with the key in {@code messageKeys}.
 * The one model read is {@link #textValueMaxLength()}, the length of the text value column.
 */
public final class ConfigurableAttributeRules {

  /** Data type code for a text attribute. */
  public static final String TYPE_TEXT = "T";
  /** Data type code for a numeric attribute. */
  public static final String TYPE_NUMBER = "N";
  /** Data type code for a calendar-date attribute. */
  public static final String TYPE_DATE = "D";
  /** Data type code for an enumeration attribute. */
  public static final String TYPE_ENUM = "L";

  /** The data type is not one of T, N, D, L. */
  public static final String MSG_UNSUPPORTED_TYPE = "ETGO_CustomFieldUnsupportedType";
  /** The type or window of a definition that already has values changed. */
  public static final String MSG_TYPE_LOCKED = "ETGO_CustomFieldTypeLocked";
  /**
   * Changing the code ({@code value}) of a definition (ETP-6584): the public API keys values by it, so it never
   * changes after creation.
   */
  public static final String MSG_CODE_LOCKED = "ETGO_CustomFieldCodeLocked";
  /** A new definition whose code does not match {@link #CODE_PATTERN} (ETP-6584). */
  public static final String MSG_CODE_INVALID = "ETGO_CustomFieldCodeInvalid";
  /**
   * The code of a definition: ASCII letters, digits and underscores, 1 to 60 characters (ETP-6584). The public API
   * uses it as a JSON key, in {@code filter[custom_fields.<code>]} and in {@code sort}.
   */
  public static final Pattern CODE_PATTERN = Pattern.compile("^\\w{1,60}$");
  /** More than one typed value column is set. */
  public static final String MSG_ONE_VALUE_COLUMN = "ETGO_CustomFieldOneValueColumn";
  /** The value is in the column of another type. */
  public static final String MSG_VALUE_TYPE_MISMATCH = "ETGO_CustomFieldValueTypeMismatch";
  /** No value, or an empty/blank text: a value is cleared by deleting it. */
  public static final String MSG_VALUE_EMPTY = "ETGO_CustomFieldValueEmpty";
  /**
   * ETP-6747: a text or list value longer than the text value column ({@link #textValueMaxLength()}); {0} the field
   * name, {1} the maximum number of characters.
   */
  public static final String MSG_VALUE_TOO_LONG = "ETGO_CustomFieldValueTooLong";
  /** The date text is not a real yyyy-MM-dd date. */
  public static final String MSG_INVALID_DATE = "ETGO_CustomFieldInvalidDate";
  /** The number text is not a number. */
  public static final String MSG_INVALID_NUMBER = "ETGO_CustomFieldInvalidNumber";
  /** The value has no active definition. */
  public static final String MSG_DEFINITION_REQUIRED = "ETGO_CustomFieldDefinitionRequired";
  /** The definition of the value is inactive. */
  public static final String MSG_DEFINITION_INACTIVE = "ETGO_CustomFieldDefinitionInactive";
  /** Value/option, definition and record do not share the client. */
  public static final String MSG_CLIENT_MISMATCH = "ETGO_CustomFieldClientMismatch";
  /** The value or option is outside the readable organizations. */
  public static final String MSG_ORG_NOT_READABLE = "ETGO_CustomFieldOrgNotReadable";
  /** The record or definition of an existing value changed. */
  public static final String MSG_VALUE_IDENTITY_LOCKED = "ETGO_CustomFieldValueIdentityLocked";
  /** A list value that is not an active option key. */
  public static final String MSG_ENUM_VALUE_NOT_OPTION = "ETGO_CustomFieldEnumValueNotOption";
  /** An option on a definition that is not a list. */
  public static final String MSG_OPTION_NEEDS_LIST = "ETGO_CustomFieldOptionNeedsList";
  /** An option without key or label. */
  public static final String MSG_OPTION_KEY_REQUIRED = "ETGO_CustomFieldOptionKeyRequired";
  /** Deleting a definition that has values: deactivate it instead (ETP-6588). */
  public static final String MSG_DEFINITION_IN_USE = "ETGO_CustomFieldDefinitionInUse";
  /** Writing a value of a record that is not editable: a document out of draft (ETP-6588). */
  public static final String MSG_RECORD_NOT_EDITABLE = "ETGO_CustomFieldRecordNotEditable";
  /** Writing a value of a processed record of a window without draft ({@link CustomFieldLock#PROCESSED}). */
  public static final String MSG_RECORD_PROCESSED = "ETGO_CustomFieldRecordProcessed";
  /** A key of a record's values that is not a custom field of the record's window (ETP-6588). */
  public static final String MSG_UNKNOWN_FIELD = "ETGO_CustomFieldUnknown";
  /** Renaming, deactivating or deleting an option key that values use. */
  public static final String MSG_OPTION_IN_USE = "ETGO_CustomFieldOptionInUse";
  /** ETP-6693: clearing (deleting or deactivating) the value of an active mandatory field; {0} the field name. */
  public static final String MSG_MANDATORY = "ETGO_CustomFieldMandatory";
  /** ETP-6693: completing a record whose active mandatory fields lack a value; {0} the missing field names. */
  public static final String MSG_MANDATORY_MISSING = "ETGO_CustomFieldMandatoryMissing";
  /** ETP-6693: a mandatory list field left without any active option. */
  public static final String MSG_MANDATORY_LIST_NEEDS_OPTION = "ETGO_CustomFieldMandatoryListNeedsOption";

  private ConfigurableAttributeRules() {
  }

  /**
   * Whether a definition data type is one the custom fields store: text, number, date or list.
   *
   * @param dataType the definition's data type code
   * @return true for the data types currently stored by the pilot
   */
  public static boolean isSupportedType(String dataType) {
    return TYPE_TEXT.equals(dataType) || TYPE_NUMBER.equals(dataType) || TYPE_DATE.equals(dataType)
        || TYPE_ENUM.equals(dataType);
  }

  /**
   * Checks the data type of a definition being written.
   *
   * @param dataType the definition's data type code
   * @return the refusal key, or null when the definition type is acceptable
   */
  public static String checkDefinitionType(String dataType) {
    return isSupportedType(dataType) ? null : MSG_UNSUPPORTED_TYPE;
  }

  /**
   * Checks the code of a definition being created (ETP-6584).
   *
   * @param code the definition's code ({@code value})
   * @return {@link #MSG_CODE_INVALID}, or null when the code matches {@link #CODE_PATTERN}
   */
  public static String checkDefinitionCode(String code) {
    return code != null && CODE_PATTERN.matcher(code).matches() ? null : MSG_CODE_INVALID;
  }

  /**
   * Checks the value columns of a value row that has no date column set.
   *
   * @param dataType the definition's data type code
   * @param text     the text value, or {@code null}
   * @param number   the number value, or {@code null}
   * @return the refusal key, or null when exactly the column of the type is set
   */
  public static String checkValueColumns(String dataType, String text, BigDecimal number) {
    return checkValueColumns(dataType, text, number, null);
  }

  /**
   * Checks that a value row sets exactly one value column, and that it is the column of the definition's type (a
   * list stores its option key as text).
   *
   * @param dataType the definition's data type code
   * @param text     the text value, or {@code null}; a blank text counts as none
   * @param number   the number value, or {@code null}
   * @param date     the date value, or {@code null}
   * @return the refusal key, or null when exactly the column of the type is set
   */
  public static String checkValueColumns(String dataType, String text, BigDecimal number, Date date) {
    if (!isSupportedType(dataType)) {
      return MSG_UNSUPPORTED_TYPE;
    }
    String effectiveText = text == null || text.isBlank() ? null : text;
    int populated = (effectiveText == null ? 0 : 1) + (number == null ? 0 : 1) + (date == null ? 0 : 1);
    if (populated > 1) {
      return MSG_ONE_VALUE_COLUMN;
    }
    if (populated == 0) {
      return MSG_VALUE_EMPTY;
    }
    boolean matches = typeColumnIsSet(dataType, effectiveText, number, date);
    return matches ? null : MSG_VALUE_TYPE_MISMATCH;
  }

  /** Whether the value column of {@code dataType} is the one set: number, date, or text for text and list. */
  private static boolean typeColumnIsSet(String dataType, String text, BigDecimal number, Date date) {
    if (TYPE_NUMBER.equals(dataType)) {
      return number != null;
    }
    if (TYPE_DATE.equals(dataType)) {
      return date != null;
    }
    return text != null;
  }

  /**
   * The request text of a number or a date, checked before core converts it: core parses dates leniently and
   * rolls an impossible one over ({@code 2026-13-45} becomes {@code 2027-02-14}), and its parse failures name
   * Java classes. A date is a strict {@code yyyy-MM-dd}, optionally followed by a {@code T} time part.
   *
   * @param number the {@code numberValue} as sent (a JSON number or text), or {@code null}
   * @param date   the {@code dateValue} as sent, or {@code null}
   * @return the refusal key, or null when both are absent or well formed
   */
  public static String checkValueInput(Object number, Object date) {
    if (number != null && !(number instanceof Number) && !isDecimal(number)) {
      return MSG_INVALID_NUMBER;
    }
    if (date != null && !isCalendarDate(date)) {
      return MSG_INVALID_DATE;
    }
    return null;
  }

  /**
   * The most characters a text or list value holds: the field length of {@code textValue} in the model
   * ({@code ETGO_ATTR_RECORD_VALUE.VALUE_TEXT}). Read from the model, not repeated here, so a wider column needs no
   * code change. The DAL refuses a longer value with a raw "Value too long" exception that names the column and
   * echoes the value: every write path checks {@link #checkTextLength} before it sets the value.
   *
   * @return the field length of the text value column
   */
  public static int textValueMaxLength() {
    return ModelProvider.getInstance()
        .getEntity(ETGOAttrRecordValue.ENTITY_NAME)
        .getProperty(ETGOAttrRecordValue.PROPERTY_TEXTVALUE)
        .getFieldLength();
  }

  /**
   * ETP-6747: checks that a text fits the text value column. Counts as the DAL does ({@link String#length()}), so a
   * text this accepts is never refused by the DAL.
   *
   * @param text      the text as sent, or {@code null}; anything but a {@code String} is left to the type checks
   * @param maxLength the most characters accepted, see {@link #textValueMaxLength()}
   * @return {@link #MSG_VALUE_TOO_LONG}, or null when the text fits or is not a text
   */
  public static String checkTextLength(Object text, int maxLength) {
    return text instanceof String && ((String) text).length() > maxLength ? MSG_VALUE_TOO_LONG : null;
  }

  private static boolean isDecimal(Object value) {
    if (!(value instanceof String)) {
      return false;
    }
    try {
      new BigDecimal(((String) value).trim());
      return true;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private static boolean isCalendarDate(Object value) {
    if (!(value instanceof String)) {
      return false;
    }
    String text = (String) value;
    if (text.length() < 10 || (text.length() > 10 && text.charAt(10) != 'T')) {
      return false;
    }
    try {
      // ISO_LOCAL_DATE resolves STRICT: month 13, day 45 and February 30 are refused, not rolled over.
      LocalDate.parse(text.substring(0, 10), DateTimeFormatter.ISO_LOCAL_DATE);
      return true;
    } catch (DateTimeParseException e) {
      return false;
    }
  }
}
