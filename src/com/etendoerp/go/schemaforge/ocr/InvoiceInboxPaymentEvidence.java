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

package com.etendoerp.go.schemaforge.ocr;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.TreeSet;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

/**
 * The printed payment evidence of a purchase invoice.
 *
 * @param raw       the payment CONDITION text as printed (days, dates), never the method
 * @param dueDate   the earliest resolved deadline
 * @param mixed     whether the schedule has several installments
 * @param methodRaw the payment METHOD text as printed (ETP-6890: transfer, direct debit, card...),
 *                  empty when the document prints none
 */
public record InvoiceInboxPaymentEvidence(String raw, LocalDate dueDate, boolean mixed,
    String methodRaw) {
  private static final int MAX_DEADLINES = 32;

  /**
   * Evidence without a printed method.
   *
   * @param raw     the payment CONDITION text as printed
   * @param dueDate the earliest resolved deadline
   * @param mixed   whether the schedule has several installments
   */
  public InvoiceInboxPaymentEvidence(String raw, LocalDate dueDate, boolean mixed) {
    this(raw, dueDate, mixed, "");
  }

  /**
   * Reads the printed payment evidence of a stored extraction. Each entry is ONE installment: its
   * printed date when it has one (a date and days on the same entry are not two installments),
   * else the date its relative days give from the invoice date. Two distinct installments, however
   * each is expressed, make the schedule mixed (as does the model's own flag), and the earliest
   * resolved deadline is then the due date. An installment that cannot be dated still counts.
   *
   * @param extraction  the stored extraction, may be {@code null}
   * @param invoiceDate the invoice date relative deadlines count from, may be {@code null}
   * @return the evidence (empty when the extraction carries none)
   */
  public static InvoiceInboxPaymentEvidence read(JSONObject extraction, LocalDate invoiceDate) {
    if (extraction == null) {
      return new InvoiceInboxPaymentEvidence("", null, false, "");
    }
    TreeSet<LocalDate> resolved = new TreeSet<>();
    int undated = collectDeadlines(extraction, invoiceDate, resolved);
    boolean mixed = extraction.optBoolean("mixed_payment_schedule", false)
        || resolved.size() + undated > 1;
    return new InvoiceInboxPaymentEvidence(OcrJson.str(extraction, "payment_terms_raw"),
        resolved.isEmpty() ? null : resolved.first(), mixed,
        OcrJson.str(extraction, "payment_method_raw"));
  }

  /**
   * Adds the date of every installment to {@code resolved} (equal dates collapse into one).
   *
   * @return how many installments carry evidence of a deadline but could not be dated
   */
  private static int collectDeadlines(JSONObject extraction, LocalDate invoiceDate,
      TreeSet<LocalDate> resolved) {
    JSONArray entries = extraction.optJSONArray("payment_deadlines");
    int count = entries == null ? 0 : Math.min(entries.length(), MAX_DEADLINES);
    int undated = 0;
    for (int index = 0; index < count; index++) {
      JSONObject entry = entries.optJSONObject(index);
      if (entry == null) {
        continue;
      }
      LocalDate date = parseDate(OcrJson.str(entry, "date"));
      if (date == null) {
        date = relativeDate(entry, invoiceDate);
      }
      if (date != null) {
        resolved.add(date);
      } else if (hasDeadlineEvidence(entry)) {
        undated++;
      }
    }
    return undated;
  }

  /** Whether an entry that could not be dated still names a deadline (a date or a day count). */
  private static boolean hasDeadlineEvidence(JSONObject entry) {
    return !OcrJson.str(entry, "date").isBlank() || OcrJson.decimal(entry, "days") != null;
  }

  private static LocalDate relativeDate(JSONObject entry, LocalDate invoiceDate) {
    BigDecimal days = OcrJson.decimal(entry, "days");
    if (days == null || invoiceDate == null || days.signum() < 0
        || days.stripTrailingZeros().scale() > 0
        || days.compareTo(BigDecimal.valueOf(36500)) > 0) {
      return null;
    }
    return invoiceDate.plusDays(days.longValueExact());
  }

  /**
   * Parses a calendar date ({@code yyyy-MM-dd}) as a date-only value.
   *
   * @param value the text, may be {@code null}
   * @return the date, or {@code null} when it is absent or malformed
   */
  public static LocalDate parseDate(String value) {
    try {
      return LocalDate.parse(value == null ? "" : value);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }
}
