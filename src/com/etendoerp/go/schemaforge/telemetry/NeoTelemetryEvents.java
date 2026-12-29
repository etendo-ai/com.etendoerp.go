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

package com.etendoerp.go.schemaforge.telemetry;

/**
 * Backend observability event names for NEO authoritative facts and timings.
 */
public final class NeoTelemetryEvents {

  public static final String BACKEND_ACCOUNTING_ENTRY_GENERATED =
      "backend_accounting_entry_generated";
  public static final String BACKEND_ACCOUNTING_ENTRY_CREATED =
      "backend_accounting_entry_created";
  public static final String BACKEND_ACCOUNTING_ENTRY_VALIDATED =
      "backend_accounting_entry_validated";
  public static final String BACKEND_ACCOUNTING_LINK_VALIDATED =
      "backend_accounting_link_validated";
  public static final String BACKEND_ACCEPTANCE_INTEGRITY_CHECK_COMPLETED =
      "backend_acceptance_integrity_check_completed";
  public static final String BACKEND_OCR_FIELD_ACCURACY =
      "backend_ocr_field_accuracy";
  public static final String BACKEND_OCR_EXTRACTION_EVALUATED =
      "backend_ocr_extraction_evaluated";
  public static final String BACKEND_BANK_MATCH_ATTEMPTED =
      "backend_bank_match_attempted";
  public static final String BACKEND_BANK_RECONCILIATION_MATCH_EVALUATED =
      "backend_bank_reconciliation_match_evaluated";
  public static final String BACKEND_ASSET_CREATED =
      "backend_asset_created";
  public static final String BACKEND_DEPRECIATION_CALCULATION_VALIDATED =
      "backend_depreciation_calculation_validated";
  public static final String BACKEND_EMAIL_INVOICE_INGESTED =
      "backend_email_invoice_ingested";
  public static final String BACKEND_INVOICE_INGESTION_COMPLETED =
      "backend_invoice_ingestion_completed";
  public static final String BACKEND_MASTER_DATA_QUALITY_EVALUATED =
      "backend_master_data_quality_evaluated";
  public static final String BACKEND_MONTHLY_CLOSE_STARTED =
      "backend_monthly_close_started";
  public static final String BACKEND_MONTHLY_CLOSE_COMPLETED =
      "backend_monthly_close_completed";
  public static final String BACKEND_ROLE_ASSIGNMENT_VALIDATED =
      "backend_role_assignment_validated";
  public static final String BACKEND_STOCK_COUNT_RECONCILED =
      "backend_stock_count_reconciled";
  public static final String BACKEND_STOCK_MOVEMENT_VALIDATED =
      "backend_stock_movement_validated";

  /**
   * One MCP tool call, emitted by {@code McpUsageLogger} (Track B2).
   * <p>
   * A projection of the {@code ETGO_MCP_USAGE} row, never a replacement for it: D24 keeps the table
   * authoritative precisely because this road can drop, cap or sample. Shape only — tool, verb,
   * target entity, field NAMES, outcome, error code, latency, byte counts. Never argument values,
   * never record identifiers, and never a feedback row's payload.
   */
  public static final String BACKEND_MCP_TOOL_CALL_COMPLETED =
      "backend_mcp_tool_call_completed";

  /**
   * ETP-5791 — a contact ({@code C_BPartner}) create was committed, on any NEO channel (REST,
   * MCP, REST/MCP batch). Emitted by {@code ContactTypeTelemetry}; properties {@code account_id},
   * {@code is_customer}, {@code is_vendor}, {@code types_source}, {@code channel},
   * {@code flag_enabled}. Never a record identifier.
   */
  public static final String BACKEND_CONTACT_CREATED = "backend_contact_created";

  /**
   * ETP-5791 — an existing contact's {@code IsCustomer}/{@code IsVendor} actually changed and the
   * write was committed. Emitted by {@code ContactTypeTelemetry}; properties {@code account_id},
   * {@code previous_is_customer}, {@code previous_is_vendor}, {@code is_customer},
   * {@code is_vendor}, {@code days_since_created}, {@code change_trigger}, {@code change_origin},
   * {@code channel}, {@code flag_enabled}. Never a record identifier.
   */
  public static final String BACKEND_CONTACT_TYPE_CHANGED = "backend_contact_type_changed";

  /**
   * ETP-5908 — a SALES goods shipment (IsSOTrx=Y, non-return document type) was completed through
   * the NEO documentAction and the completion was committed. Emitted once per completion by
   * {@code GoodsShipmentTelemetry}; properties {@code account_id}, {@code flag_enabled}. Never a
   * record identifier.
   */
  public static final String BACKEND_GOODS_SHIPMENT_COMPLETED =
      "backend_goods_shipment_completed";

  /**
   * ETP-5581 — one decision on one suggested bounce pair: applied (discarded or failed), left
   * unchecked or sent to the panel in the {@code applySuggestions} modal, or discarded / dismissed
   * ("No es un rebote") in the reconciliation panel. Emitted by {@code BankBounceKpiTelemetry},
   * flag {@code bank-bounce-suggestions} on only. Never a record identifier.
   */
  public static final String BACKEND_BANK_BOUNCE_PAIR_DECIDED =
      "backend_bank_bounce_pair_decided";

  /**
   * ETP-5581 — a pair discarded as a bounce pair was restored by {@code restorePair}. Emitted by
   * {@code BankBounceKpiTelemetry}; carries the stored signal and confidence and the whole days
   * since the discard. Never a record identifier.
   */
  public static final String BACKEND_BANK_BOUNCE_PAIR_RESTORED =
      "backend_bank_bounce_pair_restored";

  /**
   * ETP-5581 — summary of one {@code applySuggestions} call that included bounce pairs: how many
   * were shown, discarded, unchecked and sent to the panel, and whether the user changed the
   * preselection. Emitted by {@code BankBounceKpiTelemetry}.
   */
  public static final String BACKEND_BANK_BOUNCE_SUGGESTIONS_APPLIED =
      "backend_bank_bounce_suggestions_applied";

  /**
   * ETP-6247 — a remittance's SEPA file was downloaded («Descargar fichero»; the file is generated
   * on every download and never stored, so this counts downloads). Emitted by
   * {@code RemittanceFileTelemetry}, flag
   * {@code sepa-remittances} on only, once the action has succeeded (inside a batch, after the
   * batch commits). Carries the direction ({@code AR}
   * collection, {@code AP} payment), the number of distinct invoices, the channel and the role
   * groups. Never a record identifier, amount or name.
   */
  public static final String BACKEND_REMITTANCE_FILE_GENERATED =
      "backend_remittance_file_generated";

  /**
   * ETP-6365 — a manual currency was created («Nueva divisa», {@code createManualCurrency}) on any
   * channel, once the action succeeded. Emitted by {@code CurrencyConversionKpiTelemetry}, flag
   * {@code currency-conversion-v2} on only (the action is gated); properties {@code account_id},
   * {@code currency} (ISO code), {@code channel}, {@code flag_enabled}, {@code role_groups}. The
   * denominator of the Currency Conversion KPI. Never a record identifier or a rate.
   */
  public static final String BACKEND_MANUAL_CURRENCY_CREATED =
      "backend_manual_currency_created";

  /**
   * ETP-6365 — a sales or purchase invoice in a currency other than its organization's was
   * completed through the NEO {@code documentAction} ({@code CO}), flag
   * {@code currency-conversion-v2} on. Emitted once per completion by
   * {@code CurrencyConversionKpiTelemetry}; properties {@code account_id}, {@code currency} (ISO
   * code, joined to {@link #BACKEND_MANUAL_CURRENCY_CREATED}), {@code invoice_type}
   * ({@code sales|purchase}), {@code currency_origin} ({@code manual|auto}), {@code channel},
   * {@code flag_enabled}, {@code role_groups}. Never an amount, document number or record id.
   */
  public static final String BACKEND_FOREIGN_CURRENCY_INVOICE_COMPLETED =
      "backend_foreign_currency_invoice_completed";

  /**
   * ETP-6209 — the first portal link of a document was emailed (renewals, decision links and
   * re-sends excluded). Emitted by {@code PortalKpiTelemetry}; properties {@code account_id},
   * {@code type} (the portal document kind). Never a record identifier.
   */
  public static final String BACKEND_PORTAL_DOCUMENT_SENT = "backend_portal_document_sent";

  /**
   * ETP-6209 — the first portal download of a document sent with a portal link (the first PDF
   * served, the detail's automatic preview included). Emitted by {@code PortalKpiTelemetry};
   * properties {@code account_id}, {@code type}, {@code purpose} ({@code preview|download}). Never a
   * record identifier.
   */
  public static final String BACKEND_PORTAL_DOCUMENT_DOWNLOADED =
      "backend_portal_document_downloaded";

  /**
   * ETP-6209 — a quotation was accepted or rejected, from the portal or in the app. Emitted by
   * {@code PortalKpiTelemetry}; properties {@code account_id}, {@code decision}
   * ({@code accepted|rejected}), {@code source} ({@code portal|app}). Never a record identifier.
   */
  public static final String BACKEND_QUOTATION_DECIDED = "backend_quotation_decided";

  /**
   * ETP-6209 — a customer portal session started: once per session ({@code PortalSessionTracker},
   * 30 minutes idle, 12 hours at most), so a reload does not count again and two tabs opened from
   * the email are two. Emitted by {@code PortalKpiTelemetry}; properties {@code account_id},
   * {@code third_party} (keyed pseudonym of the customer), {@code entry_doc_type}, {@code origin}
   * (the link's: send, renewal, decision, shared), {@code portal_session} (keyed pseudonym of the
   * session), {@code in_universe} (entered from a send or renewal link with an origin document).
   * The denominator of the value-session KPI ({@code in_universe = true}). Never a record id.
   */
  public static final String BACKEND_PORTAL_OPENED = "backend_portal_opened";

  /**
   * ETP-6209 — a user opened a document in the portal, once per session and document. Properties
   * {@code account_id}, {@code portal_session}, {@code in_universe}, {@code origin}
   * ({@code link|home|search|list|related}), {@code doc_type}, {@code is_origin_doc}.
   */
  public static final String BACKEND_PORTAL_DOCUMENT_OPENED = "backend_portal_document_opened";

  /**
   * ETP-6209 — the first value interaction of its type in a portal session (rule v1): a document
   * other than the origin opened from Home or the search ({@code home_document}), a related one
   * ({@code related_document}), a quotation decision request sent ({@code quotation_decision}).
   * Properties {@code account_id}, {@code portal_session}, {@code in_universe}, {@code interaction},
   * {@code doc_type}.
   */
  public static final String BACKEND_PORTAL_VALUE_INTERACTION =
      "backend_portal_value_interaction";

  /**
   * ETP-6209 — a portal session's first value interaction: the numerator of the value-session KPI
   * ({@code in_universe = true}). Properties {@code account_id}, {@code portal_session},
   * {@code in_universe}, {@code first_interaction}, {@code entry_doc_type}, {@code rule}
   * ({@code v1}).
   */
  public static final String BACKEND_PORTAL_SESSION_ENGAGED = "backend_portal_session_engaged";

  /**
   * ETP-6209 — a PDF downloaded on purpose in the portal (never the detail's automatic preview),
   * once per session and document; never a value interaction. Properties {@code account_id},
   * {@code portal_session}, {@code in_universe}, {@code doc_type}, {@code is_origin_doc},
   * {@code origin} ({@code detail|list|unknown}).
   */
  public static final String BACKEND_PORTAL_PDF_DOWNLOADED = "backend_portal_pdf_downloaded";

  /**
   * ETP-6209 — the customer clicked an etendo.ai link of the portal, once per session and link.
   * Properties {@code account_id}, {@code portal_session}, {@code in_universe}, {@code reference}
   * ({@code learnMore|startFree}), {@code location} ({@code header|mobile|rail}). No URL, no
   * recipient data.
   */
  public static final String BACKEND_PORTAL_ETENDO_CLICK = "backend_portal_etendo_click";

  /**
   * ETP-6209 — a portal-related email left: {@code piece} {@code document_send} (with
   * {@code doc_type}), {@code link_renewal}, {@code decision_accept} or {@code decision_reject}.
   * Emitted by {@code PortalKpiTelemetry}; properties {@code account_id}, {@code piece},
   * {@code doc_type}. Never a record identifier.
   */
  public static final String BACKEND_PORTAL_EMAIL_SENT = "backend_portal_email_sent";

  /**
   * ETP-6230 — a productive tenant finished onboarding (emitted after the onboarding commit).
   * Emitted by {@code AccountingKpiTelemetry}; properties {@code account_id}, {@code internal}.
   */
  public static final String BACKEND_PRODUCTIVE_ENVIRONMENT_CREATED =
      "backend_productive_environment_created";

  /**
   * ETP-6230 — the owner reviewed the accounting calendar (Primeros pasos or a manual period
   * open). Once per tenant and kind. Properties {@code type}, {@code source}, {@code account_id},
   * {@code internal}.
   */
  public static final String BACKEND_CALENDAR_REVIEW_COMPLETED =
      "backend_calendar_review_completed";

  /**
   * ETP-6230 — the first period-controlled document of a review-required tenant was processed
   * (outcome probe). Once per tenant. Properties {@code operation}, {@code source},
   * {@code entity}, {@code specName}, {@code account_id}, {@code internal}.
   */
  public static final String BACKEND_FIRST_DOCUMENT_PROCESSED =
      "backend_first_document_processed";

  /**
   * ETP-6230 — a write was refused because its period is closed or missing. Every refusal.
   * Properties {@code entity}, {@code specName}, {@code operation}, {@code source},
   * {@code errorCode}, {@code account_id}, {@code internal}.
   */
  public static final String BACKEND_PERIOD_REFUSED = "backend_period_refused";

  /**
   * ETP-6051 — an invoice inbox document was confirmed into a completed purchase invoice, once, on
   * the first transition only (an idempotent or failed confirm sends nothing). Properties
   * {@code adjusted} (the KPI flag the document carried, never changed by the confirm),
   * {@code account_id} and, ETP-6615, {@code extraction_seconds} / {@code review_seconds} /
   * {@code processing_seconds} (Doubles of one decimal, 0-86400, all three or none: absent when the
   * document was not measured). Never a record identifier.
   */
  public static final String BACKEND_INVOICE_INBOX_DOCUMENT_CONFIRMED =
      "backend_invoice_inbox_document_confirmed";

  /**
   * Generic backend write-operation timing event emitted by NEO CRUD.
   */
  public static final String BACKEND_WRITE_OPERATION_COMPLETED =
      "backend_write_operation_completed";

  private NeoTelemetryEvents() {
  }
}
