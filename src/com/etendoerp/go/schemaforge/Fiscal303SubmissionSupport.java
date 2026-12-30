/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.apache.commons.lang3.StringUtils;
import org.codehaus.jettison.json.JSONObject;
import org.openbravo.base.exception.OBException;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.common.enterprise.Organization;
import org.openbravo.model.financialmgmt.accounting.coa.AcctSchema;
import org.openbravo.model.financialmgmt.calendar.Period;
import org.openbravo.module.aeat303.es.presentation.AEAT303DeclarationData;
import org.openbravo.module.aeat303.es.presentation.AEAT303DeclarationDataExtractor;
import org.openbravo.module.aeat303.es.presentation.AEAT303SubmissionRequestBuilder;
import org.openbravo.module.aeat303.es.presentation.AEAT303SubmissionResult;
import org.openbravo.module.aeat303.es.presentation.AEAT303SubmissionService;
import org.openbravo.module.taxreportlauncher.Exception.OBTL_Exception;
import org.openbravo.module.taxreportlauncher.TaxReport;
import org.openbravo.module.taxreportlauncher.erpCommon.ad_reports.OBTL_TaxReport_I;

import com.etendoerp.go.schemaforge.data.FiscalDecl;
import com.etendoerp.go.schemaforge.util.NeoMessageTranslator;

/**
 * Handles the AEAT 303 telematic submission entities — {@code GET/POST /neo/fiscal303/generate}
 * and {@code POST /neo/fiscal303/submit} — on behalf of {@link Fiscal303BoxesHandler}, which
 * constructs one instance of this class and delegates to it from {@code dispatch(...)}.
 *
 * <p>Extracted verbatim from {@link Fiscal303BoxesHandler} (ETP-4456) purely to keep that class's
 * method count under the SonarQube {@code java:S1448} threshold (it had grown to 47 methods,
 * mixing this "submission" concern with the pre-existing box-computation concern). This class is
 * exactly that concern: everything the {@code /generate} and {@code /submit} entities need, and
 * nothing else. No behavior change — every method here is a direct move, calling back into
 * {@code owner} for the routing constants, JSON-shape helpers ({@code belongsTo}/
 * {@code declarationDataJson}/{@code buildSubmissionResultJson}/{@code buildFailureJson}/
 * {@code resolveNrcForSubmission}/{@code safeFileToken}/{@code resolveDeclType}/
 * {@code resolveTaxReport}) and inherited {@link AbstractFiscalHandler} infrastructure
 * ({@code servlet}, {@code log}, {@code resolveAcctSchema}, {@code resolvePeriods},
 * {@code writeGeneratedFile}, {@code replaceIncidentsNoCommit}) that all stay declared exactly
 * where they already were. {@code owner}'s package-private/protected members are reachable here
 * because this class lives in the same package, not because of any inheritance relationship.</p>
 */
class Fiscal303SubmissionSupport {

  private static final String STATUS_SUBMITTED_ACK = "submitted_ack";
  /**
   * {@code submission_method} value set on {@link #persistSuccessfulSubmission} — the ONLY
   * server-side source of this value (ETP-4755). Distinguishes a real AEAT telematic submission
   * from the two manual paths (which collide with this exact declaration status,
   * {@link #STATUS_SUBMITTED_ACK}, but set {@code submissionMethod} themselves via the frontend's
   * PUT — see {@code FmOverlays.jsx}'s {@code PresentModal}/{@code handlePresent}) — see
   * {@code FiscalDeclCrudHandler#PROPERTY_SUBMISSION_METHOD}.
   */
  private static final String SUBMISSION_METHOD_AEAT_TELEMATIC = "aeat_telematic";
  /** {@code Model} of this handler's rows in the AEAT attempt log. */
  private static final String MODEL_303 = "303";
  private static final String ERR_NO_CERTIFICATE = "NO_CERTIFICATE";
  private static final String ERR_MISSING_PRESENTER = "MISSING_PRESENTER";
  private static final String ERR_SUBMISSION_FAILED = "SUBMISSION_FAILED";
  private static final String ERR_ALREADY_SUBMITTED = "ALREADY_SUBMITTED";
  private static final String ERR_INVALID_DECL_TYPE = "INVALID_DECL_TYPE";
  private static final String ERR_INVALID_BOX_INPUT = "INVALID_BOX_INPUT";

  /**
   * Input key of box [112] "Pago a cuenta de entregas de gasolinas, gasóleos y biocarburantes"
   * (classic {@code AEAT303Report2026.FUEL_ADVANCE_PAYMENT}; frontend {@code BOX_PARAM_MAP[112]}).
   */
  static final String FUEL_ADVANCE_PAYMENT = "303FUEL_ADVANCE_PAYMENT";
  /** First design (exercise) year whose 303 has box [112] (DR303e26v101). */
  static final int FUEL_ADVANCE_PAYMENT_FIRST_YEAR = 2026;
  /** The canonical monthly period codes that can carry box [112]: {@code 02}-{@code 12}. */
  private static final Pattern FUEL_ADVANCE_PAYMENT_PERIOD =
      Pattern.compile("0[2-9]|1[0-2]");
  /**
   * First design (exercise) year whose 303 lets a monthly January carry box [112] (DR303e27 page 1
   * position 130 Nota 8: "0 = Para los periodos 1T, 2T, 3T y 4T", no longer "y 01").
   */
  static final int FUEL_ADVANCE_PAYMENT_JANUARY_FIRST_YEAR = 2027;
  /** The monthly January period code. */
  private static final String MONTHLY_JANUARY = "01";

  /**
   * Input key of box (A) of the 2027 design, page 3: "resultado a ingresar de la anterior
   * autoliquidación ... del mismo periodo ([69] - [112] de la anterior)" (classic
   * {@code AEAT303Report2027.PREVIOUS_PERIOD_RESULT}; frontend {@code RECTIFYING_DEBIT_AMOUNT_FIELDS}).
   */
  static final String PREVIOUS_PERIOD_RESULT = "PreviousPeriodResult";
  /**
   * Input key of box (B) of the 2027 design, page 3: "importe de todas las domiciliaciones
   * anteriores no anuladas previamente" (classic {@code AEAT303Report2027.PREVIOUS_DIRECT_DEBITS_AMOUNT}).
   */
  static final String PREVIOUS_DIRECT_DEBITS_AMOUNT = "PreviousDirectDebitsAmount";
  /** First design (exercise) year whose 303 has boxes (A) and (B) (DR303e27). */
  static final int RECTIFYING_DEBIT_AMOUNTS_FIRST_YEAR = 2027;
  /** The request flag of the direct-debit cancellation mark (read by classic as "Y"). */
  static final String CANCEL_MODIFY_DEBIT = "Cancel_Modify_Debit";
  /** Integer digits a signed Lon-17 amount ({@code N 17}, 2 decimals) holds when positive. */
  private static final int SIGNED_AMOUNT_MAX_INTEGER_DIGITS = 15;

  /** A box input the request carries that the 303 cannot take (a clean 400, not a 500). */
  static final class InvalidBoxInputException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    InvalidBoxInputException(String message) {
      super(message);
    }
  }
  private static final String ERR_SNAPSHOT_FAILED = "SNAPSHOT_FAILED";
  /** Log marker for a filed declaration whose snapshot could not be stored (see applySubmittedSnapshot). */
  static final String SNAPSHOT_MISSING_MARKER = "ETGO_FISCAL_SNAPSHOT_MISSING";

  /**
   * Query params consumed structurally by this handler's own routing (year/period/tipo/id) —
   * never forwarded to {@code OBTL_TaxReport_I#generateElectronicFile} as AEAT protocol params.
   * Everything else in the request is a candidate AEAT param name owned by the frontend's own
   * {@code IDENT_PARAM_MAP}/{@code BOX_PARAM_MAP} (see {@code fiscalModelsUtils.js}), which must
   * NOT be duplicated here — those maps evolve independently of this handler.
   */
  private static final Set<String> STRUCTURAL_PARAMS =
      Set.of("year", AbstractFiscalHandler.PERIOD_KEY, "tipo", Fiscal303BoxesHandler.ID_KEY);

  private final Fiscal303BoxesHandler owner;

  Fiscal303SubmissionSupport(Fiscal303BoxesHandler owner) {
    this.owner = owner;
  }

  void handleGenerate(String orgId, int year, String period, String tipo,
      HttpServletRequest request, HttpServletResponse response) throws Exception {
    String filename = "303_" + period + "_" + year;
    HashMap<String, Object> result;
    try {
      result = generateElectronicFile(orgId, year, period, tipo, filename, request);
    } catch (IllegalArgumentException e) {
      // ETP-5187 — resolveDeclType rejects a missing/blank/unrecognized declaration type
      // instead of silently defaulting it to "N"; surface that as a clean 400 rather than
      // letting it bubble up through dispatch()'s generic 500 mapping.
      owner.servlet.sendError(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
      return;
    }
    owner.writeGeneratedFile(result, filename + ".txt", response);
  }

  /**
   * Regenerates the {@code .303} electronic file content server-side — the same reflective call
   * to the Classic {@code OBTL_TaxReport_I} implementation used by {@link #handleGenerate} for
   * downloads. Reused by the AEAT telematic submission entity ({@link #handleSubmit}) so that a
   * client-supplied file is never trusted: every submission is generated fresh from the current
   * DB state, exactly like a manual "Generar fichero" download.
   *
   * <p>Every non-structural request query parameter (i.e. anything other than {@code
   * STRUCTURAL_PARAMS}) is forwarded verbatim into {@code inputParams} — these are the
   * AEAT-protocol-named identification/box-override params the frontend builds via its own
   * {@code IDENT_PARAM_MAP}/{@code BOX_PARAM_MAP} (e.g. {@code IBAN}, {@code BIC},
   * {@code Special_Compensations}). Only declaration types {@code U}/{@code D}/{@code X}
   * (Domiciliación / Devolución / Devolución transferencia extranjero) accept or require
   * {@code IBAN} downstream in {@code AEAT303Report2014} — sending it for any other tipo (e.g.
   * {@code I}) is rejected by AEAT with error {@code EDID065}.</p>
   *
   * @return the raw result map from {@code OBTL_TaxReport_I#generateElectronicFile}, with the
   *         flat file content under key {@code "file"}
   */
  HashMap<String, Object> generateElectronicFile(String orgId, int year, String period,
      String tipo, String filename, HttpServletRequest request) throws Exception {
    boolean quarterly = period.startsWith("T");
    String valueKey = quarterly ? "AEAT303_Q_" + year : "AEAT303_M_" + year;
    boolean lastPeriod = Fiscal303BoxesHandler.isLastPeriodOfYear(quarterly, period);

    TaxReport taxReport   = owner.resolveTaxReport(orgId, valueKey, lastPeriod);
    AcctSchema acctSchema = owner.resolveAcctSchema();
    List<Period> periods  = owner.resolvePeriods(orgId, year, period);

    if (periods.isEmpty()) {
      throw FiscalDispatchErrors.noPeriods(orgId, year, period);
    }

    String yearId    = periods.get(0).getYear().getId();
    String periodIds = periods.stream().map(Period::getId).collect(Collectors.joining(","));
    String reportId  = taxReport.getId();
    String acctId    = acctSchema.getId();
    String className = taxReport.getJavaClassName();

    Map<String, String> inputParams = new HashMap<>();
    inputParams.put("FileName", filename);
    // Declaration type required by AEAT303_Utility.getCheckedInputParameter.
    // Frontend sends AEAT letter codes directly: C, I, V, U, G. Default N (zero result).
    inputParams.put("Declaration_" + Fiscal303BoxesHandler.resolveDeclType(tipo), "Y");
    // Box 65: percentage attributable to the State (always 100 for Modelo 303).
    inputParams.put("ToPublicTreasury", "100");
    mergeAeatRequestParams(inputParams, request);
    normalizeFuelAdvancePayment(inputParams, year, period);
    normalizeRectifyingDebitAmounts(inputParams, year);

    OBTL_TaxReport_I report = (OBTL_TaxReport_I)
        Class.forName(className).getDeclaredConstructor().newInstance();

    return report.generateElectronicFile(orgId, reportId, acctId, yearId, periodIds, inputParams);
  }

  /**
   * Whether a 303 period can carry box [112]: a monthly period 02-12 (DR303e26v101 page 3 [112]
   * Nota 2). Only the canonical codes {@code "02".."12"}: a quarter, January and any non-canonical
   * code ({@code "1"}, {@code "1T"}, {@code null}) cannot, so an amount there is a 400 here and
   * never reaches classic.
   *
   * @param period the declared period ({@code "T1".."T4"} or {@code "01".."12"})
   * @return {@code true} for {@code "02".."12"}
   */
  static boolean isFuelAdvancePaymentPeriod(String period) {
    return period != null && FUEL_ADVANCE_PAYMENT_PERIOD.matcher(period).matches();
  }

  /**
   * {@link #isFuelAdvancePaymentPeriod(String)} for the design of {@code year}: from 2027
   * ({@link #FUEL_ADVANCE_PAYMENT_JANUARY_FIRST_YEAR}) a monthly January ({@code "01"}) can carry
   * box [112] too; a quarter never can.
   *
   * @param period the declared period ({@code "T1".."T4"} or {@code "01".."12"})
   * @param year   the exercise, which selects the 303 design
   * @return {@code true} for {@code "02".."12"}, and for {@code "01"} from 2027
   */
  static boolean isFuelAdvancePaymentPeriod(String period, int year) {
    return isFuelAdvancePaymentPeriod(period)
        || (year >= FUEL_ADVANCE_PAYMENT_JANUARY_FIRST_YEAR && MONTHLY_JANUARY.equals(period));
  }

  /**
   * Box [112] ({@link #FUEL_ADVANCE_PAYMENT}) only exists from the 2026 design on: for an earlier
   * exercise the input is dropped (classic's report of those years never reads it, so the screen
   * and the file stay equal). From 2026 on it must be a non-negative amount (the box is unsigned
   * in the record design; classic rejects a negative too), normalised to cents with a dot.
   * <p>
   * The record design makes the box available to MONTHLY declarations from period 02 on only
   * (DR303e26v101 page 3 [112] Nota 2 "Sólo para periodo 02 y siguientes"; page 1 position 130
   * Nota 8 "0 = Para los periodos 1T, 2T, 3T, 4T y 01"), so a quarter ({@code T1}-{@code T4}) or a
   * monthly January ({@code "01"}) cannot carry it: a zero is dropped like a blank, and an amount
   * is rejected rather than silently discarded (classic throws for it too). From the 2027 design
   * on (DR303e27, ETP-6871) the January exception is gone: only a quarter cannot carry it, see
   * {@link #isFuelAdvancePaymentPeriod(String, int)}.
   *
   * @param inputParams the classic input params; modified in place
   * @param year        the exercise, which selects the 303 design (tax report {@code AEAT303_*_<year>})
   * @param period      the declared period ({@code "T1".."T4"} or {@code "01".."12"})
   * @throws InvalidBoxInputException when the amount is not a number, is negative, or is greater
   *                                  than zero in a quarter or a monthly January
   */
  static void normalizeFuelAdvancePayment(Map<String, String> inputParams, int year,
      String period) {
    String raw = inputParams.get(FUEL_ADVANCE_PAYMENT);
    if (raw == null) {
      return;
    }
    if (year < FUEL_ADVANCE_PAYMENT_FIRST_YEAR || StringUtils.isBlank(raw)) {
      inputParams.remove(FUEL_ADVANCE_PAYMENT);
      return;
    }
    BigDecimal amount;
    try {
      amount = new BigDecimal(raw.trim().replace(',', '.'));
    } catch (NumberFormatException e) {
      throw new InvalidBoxInputException(
          "Invalid amount for Modelo 303 box [112] (" + FUEL_ADVANCE_PAYMENT + "): " + raw);
    }
    if (amount.signum() < 0) {
      throw new InvalidBoxInputException(
          "Modelo 303 box [112] (" + FUEL_ADVANCE_PAYMENT + ") cannot be negative: " + raw);
    }
    BigDecimal cents = amount.setScale(2, RoundingMode.HALF_UP);
    if (!isFuelAdvancePaymentPeriod(period, year)) {
      if (cents.signum() > 0) {
        String availability = year >= FUEL_ADVANCE_PAYMENT_JANUARY_FIRST_YEAR
            ? "monthly declarations"
            : "monthly declarations from period 02";
        throw new InvalidBoxInputException("Modelo 303 box [112] (" + FUEL_ADVANCE_PAYMENT
            + ") is available only to " + availability + ": period " + period
            + " cannot carry it: " + raw);
      }
      inputParams.remove(FUEL_ADVANCE_PAYMENT);
      return;
    }
    inputParams.put(FUEL_ADVANCE_PAYMENT, cents.toPlainString());
  }

  /**
   * Boxes (A) {@link #PREVIOUS_PERIOD_RESULT} and (B) {@link #PREVIOUS_DIRECT_DEBITS_AMOUNT} only
   * exist from the 2027 design on, and only for a declaration that marks the direct-debit
   * cancellation ({@link #CANCEL_MODIFY_DEBIT} = Y): anywhere else they are dropped (classic writes
   * zeros there and never reads them, so the screen and the file stay equal). Where they apply each
   * must be a signed amount ({@code N 17} in DR303e27: 15 integer digits, 14 when negative, 2
   * decimals), normalised to cents with a dot; a blank one is dropped (classic reads it as zero).
   * The cross-check [70] = A - B stays in classic ({@code @AEAT303_RectifyingResult_Mismatch@},
   * translated by the dispatch's {@code userMessage}); the frontend checks it first.
   *
   * @param inputParams the classic input params; modified in place
   * @param year        the exercise, which selects the 303 design
   * @throws InvalidBoxInputException when an applicable amount is not a number or does not fit
   */
  static void normalizeRectifyingDebitAmounts(Map<String, String> inputParams, int year) {
    boolean applies = year >= RECTIFYING_DEBIT_AMOUNTS_FIRST_YEAR
        && "Y".equalsIgnoreCase(StringUtils.trimToEmpty(inputParams.get(CANCEL_MODIFY_DEBIT)));
    for (String key : List.of(PREVIOUS_PERIOD_RESULT, PREVIOUS_DIRECT_DEBITS_AMOUNT)) {
      String raw = inputParams.get(key);
      if (raw != null) {
        if (!applies || StringUtils.isBlank(raw)) {
          inputParams.remove(key);
        } else {
          inputParams.put(key, signedCents(key, raw).toPlainString());
        }
      }
    }
  }

  /** {@code raw} as a signed Lon-17 amount rounded to cents, or a 400 when it is not one. */
  private static BigDecimal signedCents(String key, String raw) {
    BigDecimal cents;
    try {
      cents = new BigDecimal(raw.trim().replace(',', '.')).setScale(2, RoundingMode.HALF_UP);
    } catch (NumberFormatException e) {
      throw new InvalidBoxInputException("Invalid amount for Modelo 303 (" + key + "): " + raw);
    }
    int maxIntegerDigits = cents.signum() < 0
        ? SIGNED_AMOUNT_MAX_INTEGER_DIGITS - 1
        : SIGNED_AMOUNT_MAX_INTEGER_DIGITS;
    if (cents.abs().toBigInteger().toString().length() > maxIntegerDigits) {
      throw new InvalidBoxInputException(
          "Amount out of the AEAT range for Modelo 303 (" + key + "): " + raw);
    }
    return cents;
  }

  /**
   * Forwards every request query parameter that is not {@link #STRUCTURAL_PARAMS} into {@code
   * inputParams} — verbatim, blank values skipped. These are AEAT-protocol-named identification
   * and box-override params the frontend already builds (see class-level javadoc on {@link
   * #generateElectronicFile}); this handler does not hardcode their names so the frontend's own
   * param maps can evolve independently without this merge drifting out of sync.
   */
  private static void mergeAeatRequestParams(Map<String, String> inputParams,
      HttpServletRequest request) {
    for (Map.Entry<String, String[]> entry : request.getParameterMap().entrySet()) {
      String key = entry.getKey();
      if (STRUCTURAL_PARAMS.contains(key)) {
        continue;
      }
      String[] values = entry.getValue();
      String value = values != null && values.length > 0 ? values[0] : null;
      if (StringUtils.isNotBlank(value)) {
        inputParams.put(key, value);
      }
    }
  }

  /**
   * Handles {@code POST /neo/fiscal303/submit?year=&period=&tipo=&id=<declId>}: regenerates the
   * {@code .303} file server-side and presents it to the AEAT (production, {@code PresBasicaDos})
   * or validates it only (test mode, {@code ServValiDos}), reusing the exact Classic protocol
   * implementation in {@code org.openbravo.module.aeat303.es.presentation.AEAT303SubmissionService}.
   *
   * <p>Request body (JSON): {@code { testMode, idi, nrc, presenterNif, presenterName }}.
   * {@code presenterNif}/{@code presenterName} are mandatory (AEAT Firma No Criptográfica
   * requires them; the frontend defaults them from the same org identification data already used
   * for file generation) — in test mode too, where the request is refused with
   * {@code MISSING_PRESENTER} like a production one (DIR-04, ETP-5716).</p>
   *
   * <p><b>Certificate resolution:</b> only the organization's stored certificate
   * ({@code ETSG_Certificate}, uploaded beforehand via {@code POST /neo/certificate}) is used —
   * unlike Classic's popup flow, this endpoint does NOT support a session-only certificate
   * upload fallback in the same call. A stateless single-POST API has no clean equivalent of
   * Classic's multi-step "upload cert then submit" screen flow; requiring the certificate to
   * already be stored is a simpler, better fit for Go's REST style. Test-mode (ServValiDos)
   * submissions never need a certificate at all, so this restriction only affects production.</p>
   *
   * <p><b>Persistence:</b> only a successful PRODUCTION submission updates the declaration
   * record itself (status → {@code submitted_ack}, file name set, {@code submissionMethod} →
   * {@code aeat_telematic} — ETP-4755, so this real telematic path can be told apart from the two
   * manual paths that collide on the exact same {@code submitted_ack} status) and attaches the
   * justificante PDF, both via {@link #persistSuccessfulSubmission} — matching Classic's "test submissions
   * leave no trace" rule for the declaration's own fields. A successful TEST-mode submission
   * (ServValiDos) does NOT touch the declaration record at all — no status/filename/
   * {@code fileExternal} change — but DOES attach the returned PDF as a clearly test-labeled
   * artifact via {@link #attachTestJustificante}, so the user can review it from the same
   * Justificante tab without it being confusable with a real justificante. Failed submissions
   * (either mode) never mutate the declaration and never attach anything. The AEAT-incidents
   * write ({@link #persistIncidentsBestEffort}) and this status/attachment write share ONE
   * transaction — a single {@link #commitSubmissionBestEffort} call at the end of this method,
   * not two-to-three independent commits — so a mid-process failure can't leave a reachable
   * partial state (ETP-4456 atomicity fix).</p>
   *
   * <p><b>Resubmission guard:</b> a production submission is rejected outright ({@code
   * ALREADY_SUBMITTED}, no call to the AEAT) when the declaration's status is already {@code
   * submitted_ack} — this blocks an accidental double-submission (double-click, network retry,
   * second tab) of a declaration the AEAT already accepted. Filing a genuine complementaria for
   * an already-submitted declaration is a distinct, manual process, not implemented by this
   * endpoint. Test-mode validations are never blocked by this guard: they never change
   * declaration status, so re-validating an already-submitted declaration is harmless.</p>
   *
   * <p>The resubmission and missing-presenter guards are checked via {@link
   * #rejectResubmissionOrMissingPresenter} — extracted purely to keep this method's cognitive
   * complexity under the SonarQube {@code java:S3776} threshold (ETP-4456). That extraction
   * deliberately stops short of also folding in the certificate guard below: a QA test asserts
   * {@link AEAT303SubmissionService} is never constructed at all for an already-submitted
   * declaration, so the org/service construction between the two guard groups — and therefore the
   * split point itself — must stay exactly where it already was.</p>
   */
  /**
   * The {@code errorCode} of a rejected submission input: {@link #ERR_INVALID_BOX_INPUT} for an
   * invalid box [112] ({@link #normalizeFuelAdvancePayment}), else {@link #ERR_INVALID_DECL_TYPE}
   * (the declaration type, {@code resolveDeclType}).
   */
  static String invalidInputErrorCode(IllegalArgumentException e) {
    return e instanceof InvalidBoxInputException ? ERR_INVALID_BOX_INPUT : ERR_INVALID_DECL_TYPE;
  }

  void handleSubmit(String orgId, int year, String period, String tipo, String declId,
      HttpServletRequest request, HttpServletResponse response) throws Exception {
    if (StringUtils.isBlank(declId)) {
      owner.servlet.sendError(response, HttpServletResponse.SC_BAD_REQUEST,
          "Missing required param: id");
      return;
    }

    String clientId = OBContext.getOBContext().getCurrentClient().getId();
    // tenant-ok: request declId, but belongsTo() below 404s another client/org's declaration
    FiscalDecl decl = OBDal.getInstance().get(FiscalDecl.class, declId);
    if (!owner.belongsTo(decl, clientId, orgId)) {
      owner.servlet.sendError(response, HttpServletResponse.SC_NOT_FOUND,
          "Declaration not found: " + declId);
      return;
    }

    JSONObject body = readJsonBody(request);
    boolean testMode = body.optBoolean(Fiscal303BoxesHandler.PARAM_TEST_MODE, false);
    String idi = StringUtils.defaultIfBlank(body.optString("idi", null), "ES");
    String nrc = body.optString("nrc", "");
    String presenterNif = body.optString("presenterNif", "");
    String presenterName = body.optString("presenterName", "");

    if (rejectResubmissionOrMissingPresenter(decl, testMode, presenterNif, presenterName,
        response)) {
      return;
    }

    // ETP-5725 (reopened QA review, Blocker B1) — this is the REAL AEAT telematic filing
    // (production and test-mode validation alike), distinct from the manual "Registrar/
    // Presentar" PUT-present flow (FiscalDeclCorrectiveConsistencySupport#rejectCorrectiveConsistencyViolation)
    // and from the "Generar fichero" preview (Fiscal303BoxesHandler#dispatch's GENERATE branch,
    // just above). Before this fix neither of those guards ever ran on this endpoint: a direct
    // call to /fiscal303/submit with a valid declId (or any future frontend path that reaches
    // AeatSubmitFlow without going through FmModel303Page#handlePresent's own pre-flight check)
    // could file a corrective declaration with AEAT with no presented ordinaria, or file a
    // duplicate ordinaria, with the server accepting it — exactly the invalid-AEAT-filing class
    // of bug this ticket exists to close. Same `Rectificativa=Y` dedicated, unambiguous param
    // the GENERATE branch reads (AeatSubmitFlow.jsx forwards it too, via the same shared
    // `applyIdentParams` helper generate303File uses) — never the overloaded `IsComplementary`,
    // which this same request also carries for the UNRELATED legacy "complementaria" checkbox.
    // Thrown as `AlreadySubmittedException` (reused, not a new type — see
    // AbstractFiscalHandler#guardCorrectiveConsistency's own javadoc) and caught by
    // `Fiscal303BoxesHandler#dispatch`'s shared `runDispatch`, which wraps this SUBMIT branch
    // exactly like every other one.
    boolean effectivelyCorrective = "Y".equalsIgnoreCase(request.getParameter("Rectificativa"));
    owner.guardCorrectiveConsistency(orgId, year, period, "303", effectivelyCorrective);

    // tenant-ok: orgId is dispatch's resolveEffectiveOrg() (session org), never the request
    Organization org = OBDal.getInstance().get(Organization.class, orgId);
    AEAT303SubmissionService service = new AEAT303SubmissionService();

    if (!testMode && !service.hasOrgCertificate(org)) {
      writeJson(response, HttpServletResponse.SC_CONFLICT,
          owner.buildFailureJson(false, ERR_NO_CERTIFICATE,
              NeoMessageText.text("ETGO_FiscalSubmitNoCertificate")));
      return;
    }

    String filename = "303_" + period + "_" + year;
    String fileContent;
    try {
      fileContent = fileContentOf(
          generateElectronicFile(orgId, year, period, tipo, filename, request));
    } catch (IllegalArgumentException e) {
      // ETP-5187 — resolveDeclType rejects a missing/blank/unrecognized declaration type
      // instead of silently defaulting it to "N"; a clean 400 here, not the generic 500 below,
      // which is reserved for genuine generation failures.
      writeJson(response, HttpServletResponse.SC_BAD_REQUEST,
          owner.buildFailureJson(testMode, invalidInputErrorCode(e), e.getMessage()));
      return;
    } catch (Exception e) {
      answerFileGenerationFailure(e, declId, testMode, response);
      return;
    }

    // ETP-5438 — a production filing freezes the declaration on a snapshot of the
    // GET /fiscal303/boxes figures (boxes + summary; the per-invoice sources are not kept). It is computed BEFORE the AEAT call: once Hacienda accepts
    // the filing there is no going back, so a declaration whose figures cannot be computed must
    // never reach the AEAT at all. Test mode never changes the declaration, so it takes none.
    // It is also validated against the column's AD definition here (ETP-5438 QA BUG-1): a
    // snapshot the entity would reject (too long for the AD length, or the property missing from
    // the runtime model) must fail NOW, while nothing is filed, not in persistSuccessfulSubmission
    // after Hacienda already accepted the filing. Validated, not assigned: the declaration is a
    // managed entity and the request commits even when the AEAT call fails, so assigning it here
    // would persist a snapshot on a declaration that was never submitted.
    String submittedSnapshot = null;
    if (!testMode) {
      try {
        submittedSnapshot = owner.computeSubmittedSnapshot(orgId, year, period).toString();
        FiscalSubmittedSnapshotSupport.validateSubmittedSnapshot(decl, submittedSnapshot);
      } catch (Exception e) {
        AbstractFiscalHandler.log.error("Could not compute the submission snapshot for decl="
            + declId + "; the declaration was not sent to the AEAT", e);
        writeJson(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
            owner.buildFailureJson(false, ERR_SNAPSHOT_FAILED,
                "The declaration was not submitted: its figures could not be computed ("
                    + StringUtils.defaultIfBlank(
                        NeoMessageTranslator.safeParseTranslation(e.getMessage()),
                        e.getClass().getSimpleName())
                    + ")."));
        return;
      }
    }

    AEAT303DeclarationData data = AEAT303DeclarationDataExtractor.extract(fileContent);
    String nrcToSubmit =
        Fiscal303BoxesHandler.resolveNrcForSubmission(data.getDeclarationType(), nrc);

    // From here on the AEAT is called: whatever comes back — an answer or a failure — is an
    // attempt and leaves its row in the attempt log (own connection, ETP-5716).
    FiscalAeatAttemptLog.Declaration attempted = new FiscalAeatAttemptLog.Declaration(
        MODEL_303, year, period, declId, orgId);
    FiscalAeatValidationOutcome.Path path = FiscalAeatValidationOutcome.Path.ofSubmission(testMode);
    // A real presentation is validated first, with the very file it is about to send: the
    // validator's errors stop it (nothing presented, the declaration stays a draft).
    // Null in test mode; it tells the presentation's answer whether the file went unvalidated.
    FiscalAeatSubmissionSupport.PreSubmissionValidation validation = testMode ? null
        : validateOrAnswer(service, attempted, new FiscalAeatSubmissionSupport.FileToPresent(
            AEAT303SubmissionRequestBuilder.MODELO_303, fileContent, data.getFiscalYear(),
            data.getPeriod(), idi), decl, data, response);
    if (FiscalAeatSubmissionSupport.stopsPresentation(validation)) {
      return;
    }
    String endpoint = FiscalAeatAttemptLog.endpointOf(service, testMode);
    FiscalAeatSubmissionSupport.AeatCall call = testMode
        ? () -> service.submitValidation(fileContent, data.getFiscalYear(), data.getPeriod(), idi)
        : () -> service.submitProduction(
            AEAT303SubmissionService.ProductionSubmissionRequest.builder()
                .org(org)
                .fileContent(fileContent)
                .fiscalYear(data.getFiscalYear())
                .period(data.getPeriod())
                .presenterNif(presenterNif)
                .presenterName(presenterName)
                .nrc(nrcToSubmit)
                .language(idi)
                .build());
    AEAT303SubmissionResult result;
    try {
      // Any failure around the AEAT call is an attempt (e.g. AEAT303ResponseParseException, a
      // RuntimeException that is not an OBException): recorded, then handled as before.
      result = FiscalAeatSubmissionSupport.callRecordingAttempt(owner.attemptLog, attempted,
          path, testMode, endpoint, call);
    } catch (OBException e) {
      AbstractFiscalHandler.log.error("AEAT 303 submission failed (decl=" + declId + ")", e);
      // No answer from the filing service: never sent → "AEAT unavailable, retry"; sent but
      // unanswered → "not confirmed, check the Sede". Draft, no incident (nothing was judged).
      JSONObject failure = FiscalAeatSubmissionSupport.failedCallJson(testMode, e,
          owner.buildFailureJson(testMode, ERR_SUBMISSION_FAILED,
              NeoMessageTranslator.safeParseTranslation(e.getMessage())));
      writeJson(response, HttpServletResponse.SC_BAD_GATEWAY,
          FiscalAeatSubmissionSupport.withPreValidation(failure, validation));
      return;
    }

    // The AEAT failed on its side (validator in test mode, filing service in a real filing): no
    // verdict, so no AEAT incident and the declaration stays a draft.
    JSONObject noVerdict =
        FiscalAeatSubmissionSupport.noVerdictJson(testMode, result, validation);
    if (noVerdict != null) {
      writeJson(response, HttpServletResponse.SC_OK, noVerdict);
      return;
    }
    persistIncidentsBestEffort(decl, declId, result);

    persistSuccessfulOutcome(testMode, decl, org, data, result, submittedSnapshot);

    commitSubmissionBestEffort(declId);

    writeJson(response, HttpServletResponse.SC_OK, FiscalAeatSubmissionSupport.withPreValidation(
        owner.buildSubmissionResultJson(result, data), validation));
  }

  /**
   * Answers a failed file generation: a 422 for a validation of the report, a 500 otherwise. Both
   * {@code SUBMISSION_FAILED}. Kept apart from {@link #handleSubmit} for its cognitive complexity.
   */
  private void answerFileGenerationFailure(Exception e, String declId, boolean testMode,
      HttpServletResponse response) throws Exception {
    OBTL_Exception validation = FiscalDispatchErrors.findValidation(e);
    if (validation != null) {
      AbstractFiscalHandler.log.warn("303 submission (decl=" + declId + ") rejected: "
          + FiscalDispatchErrors.describe(validation), e);
      writeJson(response, FiscalDispatchErrors.SC_VALIDATION,
          owner.buildFailureJson(testMode, ERR_SUBMISSION_FAILED,
              NeoMessageTranslator.safeParseTranslation(validation.getMessage())));
      return;
    }
    AbstractFiscalHandler.log.error("Could not generate the 303 electronic file for submission (decl=" + declId
        + "): " + FiscalDispatchErrors.describe(e), e);
    writeJson(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
        owner.buildFailureJson(testMode, ERR_SUBMISSION_FAILED,
            NeoMessageTranslator.safeParseTranslation(e.getMessage())));
  }

  /** The content of a generated 303 file; fails when the report returned none. */
  private static String fileContentOf(Map<String, Object> generated) {
    Object fileObj = generated.get("file");
    if (fileObj == null) {
      throw new OBException("generateElectronicFile returned no file content");
    }
    return fileObj.toString();
  }

  /**
   * Runs the validation that precedes a real presentation and, when it stops the presentation,
   * answers the request: the validator's errors (stored as the declaration's AEAT incidents, a
   * 200 marked {@code stage: validation}) or, only when the policy says so, the unavailable
   * validator (502). Returns the validation: the presentation goes ahead only when it
   * {@code proceed()}s, and its answer reports a validation with no verdict
   * ({@link FiscalAeatSubmissionSupport#withPreValidation}).
   */
  private FiscalAeatSubmissionSupport.PreSubmissionValidation validateOrAnswer(AEAT303SubmissionService service,
      FiscalAeatAttemptLog.Declaration attempted, FiscalAeatSubmissionSupport.FileToPresent file,
      FiscalDecl decl, AEAT303DeclarationData data, HttpServletResponse response)
      throws Exception {
    FiscalAeatSubmissionSupport.PreSubmissionValidation validation =
        FiscalAeatSubmissionSupport.validateBeforeSubmission(service, owner.attemptLog, attempted,
            file);
    if (validation.proceed()) {
      return validation;
    }
    if (validation.rejected == null) {
      writeJson(response, HttpServletResponse.SC_BAD_GATEWAY,
          FiscalAeatSubmissionSupport.validationUnavailableJson());
      return validation;
    }
    persistIncidentsBestEffort(decl, attempted.declId(), validation.rejected);
    commitSubmissionBestEffort(attempted.declId());
    writeJson(response, HttpServletResponse.SC_OK,
        FiscalAeatSubmissionSupport.validationRejectedJson(validation.rejected,
            owner.declarationDataJson(data)));
    return validation;
  }

  /**
   * Stages the declaration-side effects of a SUCCESSFUL submission (nothing for a failed one):
   * the test-labelled justificante for test mode ({@link #attachTestJustificante}), or the
   * status/snapshot update plus justificante for production ({@link #persistSuccessfulSubmission}).
   * Extracted from {@link #handleSubmit} to keep its cognitive complexity under the SonarQube
   * {@code java:S3776} threshold; same branches, same order.
   */
  private void persistSuccessfulOutcome(boolean testMode, FiscalDecl decl, Organization org,
      AEAT303DeclarationData data, AEAT303SubmissionResult result, String submittedSnapshot) {
    if (!result.isSuccessful()) {
      return;
    }
    if (testMode) {
      attachTestJustificante(decl, org, data, result);
    } else {
      persistSuccessfulSubmission(decl, org, data, result, submittedSnapshot);
    }
  }

  /**
   * Validates the two production-submission guards that must be checked BEFORE the organization
   * is loaded and {@link AEAT303SubmissionService} is even constructed — resubmission of an
   * already-accepted declaration, and missing presenter identification — writing the matching
   * error response itself and returning {@code true} when the request was rejected (the caller
   * must return immediately in that case). Test-mode validations never trip either guard: they
   * never change declaration status, so re-validating an already-submitted declaration is
   * harmless and stays allowed.
   *
   * <p>Deliberately does NOT also fold in the certificate guard: that one needs {@code org}/
   * {@code service}, which {@link #handleSubmit} only creates once these two checks pass, and a
   * QA regression test asserts {@link AEAT303SubmissionService} is never constructed at all for
   * an already-submitted declaration — moving its construction ahead of that check (by combining
   * all three guards here) would break that guarantee. Extracted from {@link #handleSubmit}
   * purely to keep its cognitive complexity under the SonarQube {@code java:S3776} threshold
   * (ETP-4456); same checks, same order, no behavior change.</p>
   */
  private boolean rejectResubmissionOrMissingPresenter(FiscalDecl decl, boolean testMode,
      String presenterNif, String presenterName, HttpServletResponse response) throws Exception {
    // Guard against a naive resubmission of a declaration already accepted by the AEAT: a
    // repeat production presentation of the SAME declaration must be filed as a "complementaria"
    // (per the AEAT protocol notes), which is a distinct, manual process with its own
    // declaration-type flag — deliberately NOT implemented here. This endpoint only blocks the
    // silent, unguarded resubmission (double-click, network retry, second tab); it never
    // attempts a complementaria filing itself. Test-mode (ServValiDos) validations never change
    // declaration status, so re-validating an already-submitted declaration is harmless and
    // stays allowed — only production resubmission is blocked.
    //
    // ETP-5438 (user decision) — "la presentación telemática debería funcionar igual que los
    // otros casos": widened from the original submitted_ack-only check to the full submitted
    // family (FiscalDeclCrudHandler#SUBMITTED_STATUSES — submitted/submitted_ext/submitted_ack),
    // the same set every other already-submitted guard in this ticket (the frontend's
    // isSubmitted, FiscalDeclCrudHandler#rejectRepresentation, AbstractFiscalHandler
    // #guardNotAlreadySubmitted) already uses. A declaration reactivated by "Reactivar
    // declaración" (back to draft) is unaffected — this only fires for a status already IN the
    // submitted family, same as every other guard in this family.
    String currentStatus = decl.getDeclarationStatus();
    // `Set.of(...)`-backed SUBMITTED_STATUSES throws NPE on `contains(null)` (JDK immutable
    // collections are null-hostile) — currentStatus is null for the many callers/tests where
    // getDeclarationStatus() is legitimately unset, so the null check must come first.
    if (!testMode && currentStatus != null && FiscalDeclCrudHandler.SUBMITTED_STATUSES.contains(currentStatus)) {
      writeJson(response, HttpServletResponse.SC_CONFLICT,
          owner.buildFailureJson(false, ERR_ALREADY_SUBMITTED,
              "This declaration was already submitted to the AEAT (status: " + currentStatus
                  + "). Resubmitting the same declaration in production is not supported here — "
                  + "filing a complementaria is a separate, manual process."));
      return true;
    }

    // DIR-04 (ETP-5716): required in test mode too — a validation run with a blank presenter
    // was answered 200 while the SPA asks for both fields before enabling "Enviar a la AEAT".
    if (StringUtils.isBlank(presenterNif) || StringUtils.isBlank(presenterName)) {
      writeJson(response, HttpServletResponse.SC_BAD_REQUEST,
          owner.buildFailureJson(false, ERR_MISSING_PRESENTER,
              "presenterNif and presenterName are required"));
      return true;
    }

    return false;
  }

  /**
   * Single commit boundary for the whole submission write path (ETP-4456 atomicity fix): the
   * incidents replace ({@link #persistIncidentsBestEffort}) and, on success, the declaration
   * status/attachment write ({@link #persistSuccessfulSubmission} / {@link
   * #attachTestJustificante}) now all land in this ONE {@code commitAndClose()} instead of the
   * previous 2-3 independent commits — a process death between those used to leave a reachable
   * partial state (e.g. incidents persisted but the declaration status/attachment not updated,
   * or vice versa). Best-effort by design: a failure here is logged but must never fail or mask
   * the submission result already computed and about to be written to the caller.
   */
  private void commitSubmissionBestEffort(String declId) {
    try {
      OBDal.getInstance().commitAndClose();
    } catch (Exception e) {
      AbstractFiscalHandler.log.error("Could not commit AEAT 303 submission persistence for declaration "
          + declId, e);
    }
  }

  /**
   * Persists (delete-then-reinsert) {@code result}'s AEAT error AND warning lists into
   * {@code ETGO_Fiscal_Decl_Incident} for {@code decl} — called on EVERY submission attempt
   * (test mode and production alike) by {@link #handleSubmit}, per explicit product decision
   * (ETP-4456), so the "Incidencias" tab always reflects only the LATEST attempt, never a stale
   * accumulation from a prior try. Errors are tagged {@code block}, warnings {@code warn} (see
   * {@link FiscalDeclCrudHandler#replaceIncidentsNoCommit}). Empty error AND warning lists (the
   * clean success case) simply leave the declaration with no incident rows. Best-effort: a
   * persistence failure here is logged and must never mask the actual submission outcome
   * {@code handleSubmit} already computed. Uses the no-commit variant deliberately — the actual
   * commit happens once, later, in {@link #commitSubmissionBestEffort}, together with the
   * declaration status/attachment write (ETP-4456 atomicity fix).
   */
  private void persistIncidentsBestEffort(FiscalDecl decl, String declId,
      AEAT303SubmissionResult result) {
    try {
      owner.replaceIncidentsNoCommit(decl, result.getErrors(), result.getWarnings());
    } catch (Exception e) {
      AbstractFiscalHandler.log.error("Could not persist AEAT incidents for declaration " + declId, e);
    }
  }

  /**
   * Persists the outcome of a successful PRODUCTION submission: declaration status →
   * {@code submitted_ack}, declaration file name set to the justificante file,
   * {@code submissionMethod} → {@link #SUBMISSION_METHOD_AEAT_TELEMATIC} (ETP-4755), the
   * submission snapshot {@link #handleSubmit} computed before calling the AEAT (ETP-5438), and the PDF
   * attached (best-effort — see {@link #attachJustificante}). Never called for test-mode results
   * (see {@link #attachTestJustificante} for that path, which attaches the PDF too but never
   * touches the declaration record) or failed submissions (see {@link #handleSubmit}).
   *
   * <p>Deliberately does NOT commit — {@code decl.save()} here and the attachment write in
   * {@link #attachJustificante} land in the same transaction as the incidents write, committed
   * once by {@link #commitSubmissionBestEffort} at the end of {@link #handleSubmit} (ETP-4456
   * atomicity fix).</p>
   */
  private void persistSuccessfulSubmission(FiscalDecl decl, Organization org,
      AEAT303DeclarationData data, AEAT303SubmissionResult result, String submittedSnapshot) {
    String fileName = "justificante-303-" + Fiscal303BoxesHandler.safeFileToken(data.getFiscalYear())
        + "-" + Fiscal303BoxesHandler.safeFileToken(data.getPeriod()) + ".pdf";
    try {
      decl.setDeclarationStatus(STATUS_SUBMITTED_ACK);
      decl.setDeclarationFileName(fileName);
      decl.setFileExternal(false);
      decl.setSubmissionMethod(SUBMISSION_METHOD_AEAT_TELEMATIC);
      applySubmittedSnapshot(decl, submittedSnapshot);
      OBDal.getInstance().save(decl);
    } catch (Exception e) {
      AbstractFiscalHandler.log.error("Could not update declaration " + decl.getId()
          + " after a successful AEAT 303 submission", e);
    }

    if (result.getPdfContent() != null) {
      attachJustificante(decl, org, fileName, result.getPdfContent());
    }
  }

  /**
   * Stores the snapshot on a declaration Hacienda has ALREADY accepted (ETP-5438 QA BUG-1). It
   * was validated against the column before the AEAT call, so a failure here is not expected;
   * should one happen anyway it must not undo the rest of the record: the declaration IS filed,
   * so it keeps {@code submitted_ack}/{@code aeat_telematic} and simply has no snapshot, which the
   * reads treat exactly like a legacy submitted declaration (served live). The failure is logged
   * as an error, never swallowed into a half-written status.
   */
  private void applySubmittedSnapshot(FiscalDecl decl, String submittedSnapshot) {
    try {
      decl.setSubmittedSnapshot(submittedSnapshot);
    } catch (Exception e) {
      // Distinct, greppable marker (ETP-5438 review S2): such a declaration is filed with
      // Hacienda but NOT frozen — find it with `grep ETGO_FISCAL_SNAPSHOT_MISSING`.
      AbstractFiscalHandler.log.error(SNAPSHOT_MISSING_MARKER + " decl=" + decl.getId() + " year="
          + decl.getFiscalYear() + " period=" + decl.getPeriod() + " — filed with the AEAT but the"
          + " submission snapshot could not be stored; it will be served live, like a declaration"
          + " presented before snapshots existed", e);
    }
  }

  /**
   * Attaches the outcome PDF of a successful TEST-mode submission (ServValiDos) to the
   * declaration's Justificante tab, deliberately WITHOUT touching {@code decl} itself — test
   * mode must stay non-authoritative: no status change, no {@code declarationFileName}/
   * {@code fileExternal} update, no {@code save()}/{@code commitAndClose()} on the declaration.
   * {@code decl} already exists and is already committed as-is; this only adds an independent
   * attachment row via the same infra {@link #persistSuccessfulSubmission} uses for production.
   *
   * <p>The filename is prefixed with {@code "TEST-"} so it can never be confused with a real
   * justificante in the attachment list. Repeated test submissions for the same declaration are
   * allowed (test-mode resubmission is not blocked by the {@code ALREADY_SUBMITTED} guard in
   * {@link #handleSubmit}) and each one produces its own attachment sharing the same filename —
   * this is intentionally not disambiguated further: {@code Attachment} rows are keyed by their
   * own id, not by filename uniqueness (see {@link NeoAttachmentsHelper#getAttachManager()} /
   * {@code AttachImplementationManager#upload}, which always creates a new row), and the
   * attachment list UI already surfaces each row's own creation timestamp, so multiple
   * same-named test attachments are distinguishable there without any extra naming scheme here.
   */
  private void attachTestJustificante(FiscalDecl decl, Organization org,
      AEAT303DeclarationData data, AEAT303SubmissionResult result) {
    if (result.getPdfContent() == null) {
      return;
    }
    String fileName = "TEST-justificante-303-" + Fiscal303BoxesHandler.safeFileToken(data.getFiscalYear())
        + "-" + Fiscal303BoxesHandler.safeFileToken(data.getPeriod()) + ".pdf";
    attachJustificante(decl, org, fileName, result.getPdfContent());
  }

  /**
   * Attaches a justificante/receipt PDF to the declaration record using the same generic
   * attachment infrastructure the {@code /neo/attachments} endpoints use
   * ({@link NeoAttachmentsHelper}), mirroring the pattern Classic uses for
   * {@code AEAT303_Presentation} ({@code AEAT303PresentationStore}). Called both for a successful
   * PRODUCTION submission ({@link #persistSuccessfulSubmission}) and a successful TEST-mode
   * submission ({@link #attachTestJustificante}); the caller decides the filename and whether any
   * other declaration field is mutated, this method only ever adds an attachment.
   *
   * <p>{@code ETGO_Fiscal_Decl} now has a registered {@code AD_Window}/{@code AD_Tab} (added in
   * the "Justificante attachment fix" follow-up — see the ETP-4456 plan doc), so
   * {@link NeoAttachmentsHelper#resolveTabId} resolves a real tab and the attach call actually
   * persists. It remains best-effort regardless of that: an attach failure here never blocks or
   * rolls back the submission response, which is why the PDF is always also returned inline
   * (base64) in the API response.</p>
   *
   * <p>Deliberately does NOT commit — {@code AttachImplementationManager#upload} itself never
   * commits (same as every other {@code /neo/attachments} caller in this module), and this
   * method now relies on {@link #commitSubmissionBestEffort} to commit once, together with the
   * incidents write and (for production) the declaration status write, instead of its own
   * independent transaction (ETP-4456 atomicity fix).</p>
   *
   * <p>The attachment itself is the model-agnostic {@link FiscalAeatSubmissionSupport#attachPdf}
   * (ETP-5716), shared with the Modelo 390 submission.</p>
   */
  private void attachJustificante(FiscalDecl decl, Organization org, String fileName,
      byte[] pdfContent) {
    FiscalAeatSubmissionSupport.attachPdf(decl, org, fileName, pdfContent, "aeat303go", "303");
  }

  private JSONObject readJsonBody(HttpServletRequest request) throws Exception {
    return FiscalAeatSubmissionSupport.readJsonBody(request);
  }

  private void writeJson(HttpServletResponse response, int status, JSONObject body)
      throws Exception {
    FiscalAeatSubmissionSupport.writeJson(response, status, body);
  }
}
