# AEAT Modelo 303 electronic submission — `POST /neo/fiscal303/submit`

**Ticket:** ETP-4456 Phase 2. Reuses Classic's already-built (Phase 1) AEAT telematic
presentation machinery — `org.openbravo.module.aeat303.es` — directly from Etendo Go's
`fiscal-models` window, no reimplementation of the AEAT protocol.

Full design rationale, decision log, and the AEAT protocol details (request/response JSON
shapes, endpoints, the JSON-protocol migration from the 2019-era form-urlencoded protocol) live
in the plan file, not duplicated here:
`../../../schema_forge/docs/plans/2026-07-15-ETP-4456-aeat-303-electronic-submission.md`
(see "⚠️ Protocol update" section for the AEAT wire-protocol reference).

Implementation: `src/com/etendoerp/go/schemaforge/Fiscal303BoxesHandler.java` (`handleSubmit` and
its private helpers — kept in this file rather than a sibling class, since the submission flow
reuses `resolveTaxReport`/`resolveAcctSchema`/`resolvePeriods`/`resolveDeclType` this handler
already has). Tests: `src-test/src/com/etendoerp/go/schemaforge/Fiscal303SubmitHandlerTest.java`
(29 tests) + `Fiscal303BoxesHandlerTest.java` (71 tests, regression guard for the rest of the
handler) — both green.

## Contract

### Request

```
POST /neo/fiscal303/submit?year=<YYYY>&period=<T1..T4|01..12>&tipo=<C|D|I|U|V|X|G|N>&id=<declId>
Content-Type: application/json
```

**POST-only — a GET is answered `405` and never reaches `dispatch`** (ETP-5027, QA F7).
`Fiscal303BoxesHandler.allowsGet` returns `false` for `submit`; `boxes`, `generate` and
`modified` are reads and keep GET. The override was missing until ETP-5027: `submit` was listed
in `isKnownEntity` and accepted by `allowsPost`, but `AbstractFiscalHandler.allowsGet` defaults
to `true`, so a GET passed the method check and went straight into a real AEAT filing.

This is **not** a drive-by or CSRF defence, and should not be described as one: NEO authenticates
with a Bearer token in the `Authorization` header, so a link, an address bar, an `<img>` prefetch
or a cross-site form carries no credential and gets a 401 whatever the method. The actual reasons,
each sufficient on its own:

- a GET with side effects lands in browser history, proxy caches and access logs;
- many HTTP clients and proxies **auto-retry GETs** but not POSTs, so a retry can re-fire a
  filing — the `ALREADY_SUBMITTED` guard limits that consequence but does not remove it;
- plain HTTP semantics: GET must be safe and idempotent, and filing a declaration is neither.

| Query param | Required | Meaning |
|---|---|---|
| `year` | yes | Fiscal year, same convention as `/fiscal303/generate`/`/fiscal303/boxes` |
| `period` | yes | Period (quarterly `1T`..`4T` or monthly), same convention as sibling entities |
| `tipo` | yes | AEAT declaration-type letter code the frontend already computes (`C`/`D`/`I`/`U`/`V`/`X`/`G`, default `N` for zero-result). `D`/`X` were silently dropped to `N` by `resolveDeclType` until an ETP-4456 "Phase 3" audit fix (commit `cc7870a1`, 2026-08-03) — see the plan doc's "Phase 3 — Audit-driven bug fixes" section |
| `id` | yes | `ETGO_Fiscal_Decl` id of the declaration being submitted — resolved and ownership-checked against the current client/org before anything else runs |

Body (JSON):

```json
{ "testMode": false, "idi": "ES", "nrc": "", "presenterNif": "B20868352", "presenterName": "F&B España, S.A" }
```

| Field | Required | Notes |
|---|---|---|
| `testMode` | no (default `false`) | `true` routes to ServValiDos (validation only, no cert, no declaration-record persistence — see "Persistence" below, which now also covers the test-mode PDF attach); `false` routes to production `PresBasicaDos` |
| `idi` | no (default `ES`) | Justificante language: `ES`/`EN`/`CA`/`GL`/`VA` |
| `nrc` | no | Only forwarded to AEAT when the declaration type is `I` (ingreso) — see `resolveNrcForSubmission` below; ignored for any other type even if present in the body |
| `presenterNif` / `presenterName` | **required**, in test mode too (DIR-04, ETP-5716) | NIF/name of the certificate holder — AEAT's Firma No Criptográfica verifies these against the certificate. The frontend defaults them from the same org-identification data (`orgIdent`) already used for file generation, but they're editable in `AeatSubmitFlow`'s confirm screen in case the certificate holder differs from the declarant |

The `.303` file content itself is **never accepted from the client** — `handleSubmit` always
regenerates it server-side via the same reflective `OBTL_TaxReport_I.generateElectronicFile(...)`
call `handleGenerate` uses for manual downloads (`generateElectronicFile`, extracted as a
package-private method precisely so both entry points share it and a submission always reflects
current DB state, exactly like a fresh "Generar fichero").

### Response

`200 OK` (submission reached the AEAT, successfully or not):

```json
{
  "status": "SUCCESS",
  "testMode": false,
  "csv": "...",
  "presentationDate": "...",
  "registryNumber": "...",
  "justificanteNumber": "...",
  "pdfBase64": "<base64 or null>",
  "pdfDownloadFailed": false,
  "errors": [],
  "warnings": [],
  "declarationData": {
    "nif": "...", "businessName": "...", "fiscalYear": "...", "period": "...",
    "declarationType": "...", "resultAmount": "...", "iban": "..."
  }
}
```

`status` is one of:

| Value | Meaning |
|---|---|
| `SUCCESS` | Production submission accepted by the AEAT |
| `TEST_SUCCESS` | ServValiDos validation accepted (declaration NOT filed — `DeclarationStatus`/`DeclarationFileName` untouched; the returned PDF is now still attached under a `TEST-`-prefixed filename, see "Persistence" below) |
| `ERROR` | Either a pre-flight failure (see `errorCode` table) or an AEAT-side rejection/error |

`declarationData` is always populated (from `AEAT303DeclarationDataExtractor.extract(fileContent)`
— parsed from the freshly-generated file, not from client input) regardless of outcome.
`pdfBase64` is `null` when the result carries no PDF bytes (e.g. `pdfDownloadFailed=true`, or an
AEAT-side error). `errors`/`warnings` are the raw AEAT-reported strings (`respuesta.errores` /
`avisos`), passed through unmodified — no re-wording.

Non-200 pre-flight failures use `buildFailureJson(testMode, errorCode, message)`, same overall
shape minus `declarationData`/`csv`/etc:

```json
{ "status": "ERROR", "testMode": false, "errorCode": "NO_CERTIFICATE", "errors": ["..."], "warnings": [] }
```

| `errorCode` | HTTP status | Fires when | Notes |
|---|---|---|---|
| (none — plain `sendError`, no JSON body) | `400` | `id` query param missing/blank | Not a `buildFailureJson` shape — a bare `sendError`, matches the sibling entities' convention |
| (none — plain `sendError`, no JSON body) | `404` | `id` doesn't resolve to a declaration belonging to the current client/org (`belongsTo`) | Same as above — no JSON body |
| `INVALID_BOX_INPUT` | `400` | The request carries box [112] `303FUEL_ADVANCE_PAYMENT` that is not a number, is negative, or is greater than zero in a period that cannot carry it — a quarter (`T1`–`T4`), or before 2027 a monthly January (`01`) — for an exercise of 2026 on (`Fiscal303SubmissionSupport.normalizeFuelAdvancePayment`, ETP-5716/ETP-6871); or, for an exercise of 2027 on with `Cancel_Modify_Debit=Y`, a box (A) `PreviousPeriodResult` / (B) `PreviousDirectDebitsAmount` that is not a number or outside the signed Lon-17 range (`normalizeRectifyingDebitAmounts`, ETP-6871) | Checked while the file is generated, before any AEAT call; `GET /fiscal303/generate` answers the same case with a plain `400`. See "Box [112]" and "Boxes (A) and (B)" below |
| `MISSING_PRESENTER` | `400` | Either `presenterNif` or `presenterName` is blank, production or test mode | Since DIR-04 (ETP-5716) test mode triggers it too: a validation run with a blank presenter used to answer `200`. Checked after the production-only `ALREADY_SUBMITTED` guard, before any AEAT call |
| (none — plain `sendError`, no JSON body) | `409` | The corrective/ordinaria consistency rule is violated — see "Corrective/ordinaria consistency guard" below | Checked for BOTH `testMode` values (unlike every other row in this table, which is production-only) — a test-mode filing of an inconsistent declaration is just as wrong a state to validate as a production one |
| `NO_CERTIFICATE` | `409` | Production and `AEAT303SubmissionService.hasOrgCertificate(org)` is false | Checked **before** constructing `AEAT303SubmissionService` for the actual submission — session-cert upload is NOT supported by this endpoint (see below). The `errors` text is `ETGO_FiscalSubmitNoCertificate` in the request language (`NeoMessageText`, ETP-6158; was a hardcoded English sentence) — see neo-headless.md §4.17 |
| `ALREADY_SUBMITTED` | `409` | Production and the declaration's `DeclarationStatus` is already in the submitted family (`submitted`, `submitted_ext`, `submitted_ack`) | The idempotency guard (BUG-1 fix, widened in ETP-5438) — see dedicated section below |
| `SNAPSHOT_FAILED` | `500` | Production, file generated, but the submission snapshot (the `GET /fiscal303/boxes` figures) could not be computed or would not fit the column | Checked **before** the AEAT call — the declaration is never sent to Hacienda without its frozen figures (ETP-5438). See "Submission snapshot" below |
| `NOT_VALIDATED` | `200` | Test mode (`testMode=true`) and the validator answered with its own service failure (`EV0` with an AEAT-side marker: "No existe información del modelo", "jdbc/… no disponible", "Error al generar el PDF"…, ETP-5716) — see "Validation before a real presentation" below | Body `{ "status": "ERROR", "testMode": true, "errorCode": "NOT_VALIDATED", "errors": [<the AEAT text>] }`; no AEAT incident is stored (the previous ones are kept). The one `errorCode` that reached the AEAT: it says the file could not be validated, not that it is wrong |
| `VALIDATION_UNAVAILABLE` | `502` | Production, the pre-presentation validation got no answer and `PRESENT_WHEN_VALIDATOR_UNANSWERED` is `false` (it ships `true`, so this does not fire) | `stage: "validation"`; see "Validation before a real presentation" below |
| `SUBMISSION_FAILED` | `422` (the file is refused by a validation), `500` (file-generation failure) or `502` (AEAT call itself threw `OBException`) | File regeneration threw, or `AEAT303SubmissionService.submitProduction`/`submitValidation` threw `OBException` (e.g. connection error, unsupported-charset gate, non-JSON response) | The one case where a raised exception maps to this code; a non-`OBException` runtime exception is a known, accepted gap (see "Known gaps") |
| `AEAT_UNAVAILABLE` | `200` (the filing service answered with its own outage) or `502` (it could not be connected to) | Production (`testMode=false`): PresBasicaDos answered only `EV0` errors with an AEAT-side service-failure marker (`FiscalAeatSubmissionSupport.isFilingServiceFailure`, same rule as the validator's `isAeatServiceFailure`), or `submitProduction` failed in the **connect phase** — the request certainly never reached the AEAT (`classifyFilingNoAnswer` → `NOT_SENT`, see below) — ETP-5716 | Nothing presented, nothing judged: the declaration stays a draft, **no AEAT incident is written** (the previous ones are kept), the attempt row is `not_validated` (code `EV0`) or `connection_failure`. `errors` carries the AEAT text (empty when it did not answer); `preValidation` still applies. The front end shows `fm.aeat.error.aeatUnavailable` ("…try again later") in an amber banner. A non-connection `OBException` stays `SUBMISSION_FAILED`; a genuine rejection stays `200 ERROR` with incidents |
| `AEAT_UNCONFIRMED` | `502` | Production: `submitProduction` failed **after the request may have been sent** — read timeout, reset/EOF after sending, or any transport failure that cannot be placed in the connect phase (`classifyFilingNoAnswer` → `UNCONFIRMED`) — ETP-5716 review W1 | The AEAT may have received and registered the filing, so it is never presented as "try again": the declaration stays a draft, **no AEAT incident is written**, the attempt row is `connection_failure` (the closest existing outcome: no answer came back). `errors` is empty; `preValidation` still applies. The front end shows an amber "Presentación sin confirmar" banner telling the user to check the AEAT Sede and, if it appears as filed, register it through `fm.present.register_section.title` ("Registrar presentación"); otherwise send it again |

**No answer from a real filing: connect phase vs after sending (ETP-5716).** The classic service wraps
the `IOException` of its `HttpURLConnection` in an `OBException`. `FiscalAeatSubmissionSupport.classifyFilingNoAnswer`
reads the OUTERMOST `IOException` of the cause chain (the one the connection threw; a nested cause only
says why): `ConnectException`, `UnknownHostException`, `NoRouteToHostException`,
`PortUnreachableException`, `SSLHandshakeException` (the request body is written only after the TLS
handshake) and a `SocketTimeoutException` whose message is the JDK's "Connect timed out" are the
connect phase → `AEAT_UNAVAILABLE`. Any other `IOException` — "Read timed out", "Connection reset",
EOF, or one that cannot be placed — is `AEAT_UNCONFIRMED`: the safe default, because telling the
user to retry a filing the AEAT may already hold risks a double presentation. No `IOException` →
`SUBMISSION_FAILED`. Test mode is never classified (nothing is filed there).

An AEAT-side rejection that the service parses successfully (e.g. the E0100803 "double space in
razón social" case from real hands-on testing) is **not** an `errorCode` — it's a normal `200`
response with `status: "ERROR"` and the AEAT's own messages in `errors[]`. `errorCode` is reserved
for pre-flight failures that never reached the AEAT, plus the two validator outcomes above
(`NOT_VALIDATED`, `VALIDATION_UNAVAILABLE`), which say the file could not be validated, not that the
AEAT rejected it.

### Box [112] — fuel advance payments (ETP-5716)

Box [112] of the 2026 design (DR303e26v101, page 3 position 391: *pago a cuenta de entregas de
gasolinas, gasóleos y biocarburantes posteriores a la ultimación del régimen de depósito distinto
del aduanero atribuible a la Administración del Estado*, the sum of box 36 of the period's modelos
319) is a manual input: Etendo does not keep the modelo 319. The frontend sends it as
`303FUEL_ADVANCE_PAYMENT` (`BOX_PARAM_MAP[112]`, value of `manualOverrides[112]`), like every other
manual box, to `/generate` and `/submit`. Before forwarding it, `normalizeFuelAdvancePayment`:

- drops it for an exercise before 2026 (the year selects the `AEAT303_*_<year>` tax report and so
  the classic report class; only `AEAT303Report2026` reads it), and drops a blank value;
- answers `400` (`INVALID_BOX_INPUT` on `/submit`) when it is not a number or is negative — the box
  is unsigned ("Num") and classic `AEAT303Report2026.getFuelAdvancePayment` rejects it too;
- in any period other than the canonical monthly `02`–`12` — a quarter (`T1`–`T4`), a monthly
  January (`01`) or a non-canonical code — drops a zero like a blank and answers the
  same `400` for an amount greater than zero: the record design makes [112] available only to
  MONTHLY declarations from period 02 on (DR303e26v101 page 3 [112] Nota 2 "Sólo para periodo 02
  y siguientes"; page 1 position 130 Nota 8 "0 = Para los periodos 1T, 2T, 3T, 4T y 01"). A typed
  amount is rejected, not silently discarded, so the file never differs from what the user
  entered (`isFuelAdvancePaymentPeriod`);
- otherwise forwards it normalised to cents with a dot (`123,45` → `123.45`).

Classic writes it at position 391, takes it off the result — [71] = [69] − [70] + [109] − [112]
(position 408) — and sets page 1 position 130 ("con derecho a deducir pago a cuenta …") to `0`
for 1T–4T and 01, and for a monthly 02–12 to `1` when [112] is greater than zero, `2` otherwise
(`AEAT303Report2026.checkFuelAdvancePaymentPeriod` throws an `OBException` if a [112] greater than
zero reaches it for a quarter or January anyway). The screen locks the cell for those periods too
(`fiscal-models.md`, "Casilla 112"), and the 390 preload drops a [112] stored on them. `GET /fiscal303/boxes` does not compute it (it is a manual box, the
screen applies it like [70]/[109]); the 390 preload reads it from `manualOverrides`
(`aeat-390-endpoints.md`, "303 → 390 mapping"). Tests: `Fiscal303SubmitHandlerTest`
(`*Box112*`, `testNormalizeFuelAdvancePayment_*`), classic `AEAT303Report2026Test`.

**2027 design (DR303e27, ETP-6871).** Page 1 position 130 Nota 8 now reads "0 = Para los periodos
1T, 2T, 3T y 4T": a monthly January carries [112] like 02–12. `isFuelAdvancePaymentPeriod(period,
year)` accepts `01` from `FUEL_ADVANCE_PAYMENT_JANUARY_FIRST_YEAR` (2027) on, for both
`normalizeFuelAdvancePayment` and the 390 preload; quarters keep the `400`. Position 130 is
written by classic `AEAT303Report2027#generatePage1`; GO neither computes nor checks it.

### Boxes (A) and (B) — rectificativa that cancels its direct debits (2027 design, ETP-6871)

DR303e27 page 3 adds two signed amounts (`N`, Lon 17) read by classic `AEAT303Report2027` only
when the direct-debit cancellation mark is `X` (`Cancel_Modify_Debit=Y`); otherwise it writes
zeros:

- (A) `PreviousPeriodResult` — resultado a ingresar de la autoliquidación anterior del mismo
  periodo ([69] − [112] de la anterior);
- (B) `PreviousDirectDebitsAmount` — importe de todas las domiciliaciones anteriores no anuladas
  previamente.

The frontend sends them (`applyIdentParams`, `fiscal-models.md` "Rectificativa boxes (A) and
(B)"); they reach `inputParams` through the generic `mergeAeatRequestParams`. Then
`normalizeRectifyingDebitAmounts` drops both for an exercise before 2027
(`RECTIFYING_DEBIT_AMOUNTS_FIRST_YEAR`) or without the mark, drops a blank one (classic reads it
as zero), and otherwise normalises each to cents with a dot or answers `400`
(`INVALID_BOX_INPUT`) when it is not a number or does not fit (15 integer digits, 14 when
negative). The cross-check "[70] = A − B" stays in classic, which throws
`@AEAT303_RectifyingResult_Mismatch@`; the dispatch translates it through `AD_MESSAGE`
(`AbstractFiscalHandler#userMessage` on `/generate`, `NeoMessageTranslator.safeParseTranslation` in
`SUBMISSION_FAILED` on `/submit`), and the screen blocks the mismatch before the request. Tests:
`Fiscal303SubmitHandlerTest` (`testNormalizeRectifyingDebitAmounts_*`).

## Reuse pattern: direct import, not reflection

Unlike `handleGenerate`'s file generation (which resolves the report class name from an AD_COLUMN
and instantiates it reflectively, since different report years/models plug in different Java
classes), the submission path imports and calls Classic's presentation classes **directly**:

- `org.openbravo.module.aeat303.es.presentation.AEAT303SubmissionService`
- `org.openbravo.module.aeat303.es.presentation.AEAT303DeclarationDataExtractor`
- `org.openbravo.module.aeat303.es.presentation.AEAT303DeclarationData`
- `org.openbravo.module.aeat303.es.presentation.AEAT303SubmissionResult`

This mirrors the precedent already established elsewhere in this same handler
(`AEAT303CalculationsHelper`, used by `handleGenerate`/`handleBoxes`) — `com.etendoerp.go`
already has `org.openbravo.module.aeat303.es` on its compile classpath, so there is no need for
reflection here; the presentation classes are just regular Java dependencies.

**Why this is safe:** `AEAT303SubmissionService` (and everything it calls —
`AEAT303SubmissionRequestBuilder`, `AEAT303ResponseParser`, `AEAT303CertificateSessionService`)
has **no dependency on `HttpServletRequest` or the HTTP session**. Its public methods
(`submitProduction(ProductionSubmissionRequest)`, `submitValidation(fileContent, fiscalYear,
period, language)`, `hasOrgCertificate(Organization)`) take only plain data (an `Organization`,
strings, an optional session-certificate object) and return a plain `AEAT303SubmissionResult`
DTO. Classic's own UI (`AEAT303PresentationServlet`) happens to call the *same* service methods
from a servlet with session state, but the service itself never reaches into that context — so
calling it from Go's stateless, single-POST `NeoServlet` request/response cycle is exactly as
valid as calling it from Classic's multi-screen popup. This was confirmed by reading the class
(see `AEAT303SubmissionService.java`), not assumed.

One real behavioral difference this reuse inherits transparently: `submitProduction` already
handles the AEAT's own two-step response shape for production (`urlPdf` in the JSON response,
followed by an automatic authenticated GET to fetch the actual PDF bytes) and its own
`pdfDownloadFailed` degradation (submission still counted successful, PDF just missing) — Go's
handler does not need to know any of that, it only reads the final `AEAT303SubmissionResult`.

**Model parameter (ETP-5716).** The classic service is not 303-specific on the wire:
PresBasicaDos / ServValiDos are generic direct-presentation services. `ProductionSubmissionRequest
.Builder#modelo(...)` and `submitValidation(modelo, …)` select the model; both default to `303`,
so this endpoint (which never sets it) sends exactly what it always did. Modelo 390 uses them with
`390` / `0A` — see `aeat-390-endpoints.md`. The response JSON builders and the justificante PDF
attachment of this endpoint now live in `FiscalAeatSubmissionSupport` (moved verbatim, shared with
`/fiscal390/submit`); `Fiscal303BoxesHandler#buildSubmissionResultJson`/`buildFailureJson` and
`Fiscal303SubmissionSupport#attachJustificante` delegate to it.

## Certificate flow: no session-upload fallback here

Classic's popup flow supports two certificate sources: the organization's stored certificate
(`ETSG_Certificate` via `SifGeneralUtils`), or — if the org has none — a session-only `.p12`
upload that is used for that one submission and never persisted
(`AEAT303CertificateSessionService`).

**This endpoint only supports the first.** Production submission requires the certificate
already stored via the existing `POST /neo/certificate` (same store `fiscal-config`'s
`CertModal.jsx` writes to, through `NeoCertificateHelper` → Classic's `AddCertificateToOrg`). If
`hasOrgCertificate(org)` is false, the request is rejected with `NO_CERTIFICATE` before
`AEAT303SubmissionService` even attempts to build an SSL context.

This is a deliberate design decision, not an oversight: a stateless single-POST API has no clean
equivalent of Classic's multi-screen "upload cert → confirm → submit" flow — there is no place to
hold an uploaded-but-not-yet-submitted certificate between two separate HTTP requests without
inventing new session/temp-storage machinery. Test-mode (ServValiDos) submissions need no
certificate at all, so this restriction only ever affects production submissions.

## Idempotency guard (`ALREADY_SUBMITTED` — BUG-1 fix)

**What it blocks:** a production (`testMode=false`) submission of a declaration whose
`ETGO_Fiscal_Decl.DeclarationStatus` is already in the submitted family
(`FiscalDeclCrudHandler.SUBMITTED_STATUSES`: `submitted`, `submitted_ext`, `submitted_ack`) is
rejected outright —
`409 Conflict`, `errorCode: "ALREADY_SUBMITTED"` — **before** `AEAT303SubmissionService` is even
constructed. This is verified in `Fiscal303SubmitHandlerTest.
testHandleSubmit_alreadySubmittedDeclaration_blocksResubmission` via Mockito's
`mockConstruction(...).constructed().isEmpty()` — the strongest available proof that no AEAT call
of any kind could have happened for this request.

Motivation: without this guard, a double-click, a network retry, or a second open tab on an
already-successfully-submitted production declaration would silently fire a **second real
submission to the live AEAT service**. Per the AEAT protocol, a genuine repeat presentation of the
same declaration must be filed as a "complementaria" (a distinct declaration type with its own
flag) — a plain resubmission is not the correct way to correct or repeat a filing.

**Scope widened in ETP-5438.** The original BUG-1 guard only matched `submitted_ack`; ETP-5438
widened it to the full submitted family so it matches every other "already presented" guard
(`FiscalDeclCrudHandler#rejectRepresentation` for the PUT re-presentation path and
`AbstractFiscalHandler#guardNotAlreadySubmitted` for `generate`, both also `409`). The pure reads
`GET /fiscal303/boxes` and `GET /fiscal349/operators` are deliberately **not** gated — for a
submitted declaration they return its persisted submission snapshot without recomputing, and
only a legacy one (presented before snapshots existed) is computed live, once per browser session,
by the frontend. Full rationale: `schema_forge/docs/generated-custom-windows/fiscal-models.md`, section
"Freeze once presented".

**What it does NOT block:** test-mode (`testMode=true`) resubmissions of an already-submitted
declaration are explicitly allowed — ServValiDos never mutates declaration status (see
"Persistence" below), so re-validating an already-submitted declaration is harmless. This is
covered by its own dedicated test
(`testHandleSubmit_testModeResubmissionOfAlreadySubmittedDeclaration_isAllowed`).

**Explicit non-goal:** this fix does **not** implement "complementaria" filing support. Filing a
legitimate correction/repeat of an already-submitted declaration is a separate, manual AEAT
process with its own declaration-type flag, deliberately out of scope here — the guard only stops
the *accidental*, unguarded resubmission path.

The frontend surfaces this with a dedicated message (`fm.aeat.error.alreadySubmitted`, both
locales) instead of dumping the generic AEAT error list, and — like `MISSING_PRESENTER` but unlike
`NO_CERTIFICATE` — shows no "go to fiscal-config" shortcut button (that stays correctly gated to
`NO_CERTIFICATE` only, since a certificate is not what's missing here).

## Corrective/ordinaria consistency guard (ETP-5725 reopened, review Blocker B1)

Added in the same reopened round as the two guards below it, after review found this endpoint was
the one call site that could still file an invalid declaration with the AEAT even though the
manual "Registrar/Presentar" (`PUT /fiscal{model}/declarations`) and "Generar fichero" (`generate`)
paths were already gated: a corrective (rectificativa) declaration filed with no presented
ordinaria for the same period, or a second ordinaria filed when one was already presented.
`handleSubmit` now calls the same `AbstractFiscalHandler#guardCorrectiveConsistency` the `generate`
branch uses, right after the resubmission/missing-presenter guard and before the certificate check
or any AEAT call — reading the declaration's effective corrective/ordinaria identification from
the request's own `Rectificativa=Y` param (not a persisted row — see the full rationale in
`../../../schema_forge/docs/generated-custom-windows/fiscal-models.md`, "Hard corrective/ordinaria
consistency + asymmetric reactivation guard"). Unlike `ALREADY_SUBMITTED`/`MISSING_PRESENTER`/
`NO_CERTIFICATE`, this check runs for **both** `testMode` values — a test-mode filing of an
inconsistent declaration validates the same wrong state against AEAT as a production one would, so
there is no reason to let test mode bypass it. On violation it throws the reused
`AlreadySubmittedException` and is caught by the shared `runDispatch`, producing a plain `409`
`sendError` with **no JSON body** (same shape as the `id`-missing/404 rows above, not the
`buildFailureJson` shape the other `errorCode`s use) — the frontend's `AeatSubmitFlow.jsx` falls
back to its generic AEAT-error display for this case, since there is no `errorCode` to switch on.
The full business rule (both directions, the other 3 call sites, the reactivation guard, and the
UX) lives in the fiscal-models functional guide, not duplicated here.

## Persistence

**Only a successful PRODUCTION submission mutates the declaration record**
(`persistSuccessfulSubmission`): `DeclarationStatus` → `submitted_ack`, `DeclarationFileName` set
to a generated justificante filename, `FileExternal` set to `false`, `Submitted_Snapshot` set to the
figures-only boxes snapshot computed before the AEAT call (ETP-5438, see below), staged via `decl.save()`.
Test-mode submissions (success or error) and failed production submissions never touch the
declaration row — matching Classic's "test submissions leave no trace" rule.

`handleSubmit` branches on success: `testMode ? attachTestJustificante(...) :
persistSuccessfulSubmission(...)`. **`attachTestJustificante` (ETP-4456, 2026-07-28)** attaches the
AEAT-returned PDF to the declaration for a successful test-mode (`TEST_SUCCESS`) submission too —
under a distinct filename, `"TEST-justificante-303-<year>-<period>.pdf"`, so it's unambiguous in the
attachments list — by calling the same existing `attachJustificante(...)` helper `
persistSuccessfulSubmission` uses. It does **not** call any setter on the declaration and never
saves it: `DeclarationStatus`/`DeclarationFileName`/`FileExternal` remain exactly as they were
before the request, preserving the "test submissions leave no trace" rule stated above at the
record level — only the attachment (a side effect of `AttachImplementationManager`, not of the
declaration entity itself) is new. See the "Justificante" tab section in
`../../../schema_forge/docs/generated-custom-windows/fiscal-models.md` and the "Phase 2.2" section
in the plan doc for the frontend wiring that surfaces this (the `receiptRefreshTick` refresh, since
test mode has no status change to key off of).

### Submission snapshot (`Submitted_Snapshot`, ETP-5438)

A production submission also freezes the declaration's figures: `handleSubmit` calls
`owner.computeSubmittedSnapshot(orgId, year, period)` right after the `.303` file is generated and
**before** `submitProduction` is called.

- **Contents — figures only, size-bounded.** It is the `GET /fiscal303/boxes` payload (same code
  path `computeLivePayload`, same effective org; re-serialized through `JSONObject`) with the
  per-invoice `sources` array replaced by its row count, `sourceCount`: `{boxes, summary,
  sourceCount}`. A period can hold tens of thousands of invoices, and the snapshot is also
  returned by every `GET /declarations`, so per-invoice rows are never kept.
- **Validated before filing.** The snapshot is checked against the entity's own
  `submittedSnapshot` property (`FiscalSubmittedSnapshotSupport#validateSubmittedSnapshot` — AD length and
  domain type, without assigning it). If the compute or that check fails, the request answers
  `500` `SNAPSHOT_FAILED` and the AEAT is never contacted: once Hacienda accepts a filing it cannot
  be undone, so a declaration must not end up presented without its snapshot. The column is a
  TEXT/CLOB with AD `FIELDLENGTH` 1,000,000 (it first shipped with 2,000, which the entity
  validator enforced — ETP-5438 QA BUG-1). **Deploy order:** `update.database` must ship together
  with this Java, since every declaration read touches the new `submittedSnapshot` property.
- **Stored with the filing.** `persistSuccessfulSubmission` stores it in
  `ETGO_Fiscal_Decl.Submitted_Snapshot` (`FiscalDecl#setSubmittedSnapshot`) in the same single
  commit as the status change. Should storing it still fail after the filing (not expected — it
  was validated), the declaration keeps `submitted_ack`/`aeat_telematic` and is saved without a
  snapshot, so it is served live like a declaration presented before snapshots existed; the
  failure is logged as an error with the greppable marker `ETGO_FISCAL_SNAPSHOT_MISSING` (plus
  the declaration id, year and period), never left as a half-written record.

From then on `GET /fiscal303/boxes` returns that snapshot as-is (no `sources`) instead of
recomputing from the current invoices. Test mode takes no snapshot (it never changes the
declaration). The manual presentation paths (`PUT /fiscal303/declarations`, both models) take the
same kind of snapshot through `FiscalSubmittedSnapshotSupport#applyTransition`; see
`../../../schema_forge/docs/generated-custom-windows/fiscal-models.md` ("Freeze once presented")
for the full contract.

**Single atomic commit (ETP-4456 "Phase 3" fix, commit `abf40953`, 2026-08-03).** Earlier revisions
of `handleSubmit` issued up to 3 independent commits (incidents, declaration status, attachment) —
an audit found this let a mid-process failure leave a reachable partial state (e.g. incidents
persisted but the status/attachment write never happening). Fixed by moving every write onto one
shared, uncommitted `OBDal` transaction: `persistIncidentsBestEffort` and
`persistSuccessfulSubmission`/`attachTestJustificante` all stage their changes without committing,
and `handleSubmit` commits exactly once at the end via `commitSubmissionBestEffort(declId)` (a
single `OBDal.getInstance().commitAndClose()`, itself best-effort — a commit failure is logged and
never re-thrown, since the AEAT submission itself already succeeded or failed independently of
persistence). This does not change any response shape or behavior described above — only the
transaction boundary.

### AEAT validation errors and warnings — persisted on every attempt (`ETGO_Fiscal_Decl_Incident`, ETP-4456)

Unlike the declaration-record mutation above (production-success only), `handleSubmit` persists
BOTH the AEAT-reported error list AND warning list on **every** submission attempt — test mode and
production, success or failure alike — via
`replaceIncidents(decl, result.getErrors(), result.getWarnings())` (`AbstractFiscalHandler` →
`FiscalDeclCrudHandler#replaceIncidents`), called right after `result` is obtained, unconditionally
(not gated by `result.isSuccessful()`). `replaceIncidents` always deletes every existing
`ETGO_Fiscal_Decl_Incident` row for the declaration first, then inserts one row per entry in
`result.getErrors()` (tagged `severity = "block"`) followed by one row per entry in
`result.getWarnings()` (tagged `severity = "warn"`) — each a raw `"CODE - message"` AEAT string,
split via `FiscalDeclCrudHandler#splitAeatError`. Deduplication is applied independently per
severity group — an error and a warning sharing the exact same raw text are persisted as two
distinct rows, never collapsed. A successful attempt has both lists empty, so the declaration
simply ends up with zero incident rows — no separate success-path branch needed. Best-effort:
wrapped in its own try/catch in `handleSubmit`, logged on failure, never allowed to mask the
actual submission response already computed.

**Table `ETGO_Fiscal_Decl_Incident`:** `ETGO_Fiscal_Decl_Incident_ID` (PK, VARCHAR32) + the
standard client/org/audit columns + `ETGO_Fiscal_Decl_ID` (FK to `ETGO_Fiscal_Decl`, Java property
`fiscalDeclaration`) + `CODE` (VARCHAR, the AEAT error code, e.g. `35068` or `E010124`) + `MESSAGE`
(long text — AEAT's free-text error description) + `SEVERITY` (VARCHAR(200), added in this
increment — `"block"` for errors, `"warn"` for warnings; a row with no/blank value defaults to
`"block"` via `FiscalDeclCrudHandler#resolveSeverity`, covering rows persisted before this column
existed). As of ETP-4456 "Phase 3" (commit `7b4ec136`, 2026-08-03), the column also carries a DB
`CHECK` constraint restricting stored values to `block`/`warn` only.

**Read endpoint:** `GET /fiscal303/incidents?id=<declId>` (also reachable as `/fiscal349/incidents`
for free — same generic table, only 303 writes to it today) → ownership-checked the same way as
`/fiscal303/declarations`, returns `{"data":[{"code","message","severity"}, ...]}`. Consumed by the
frontend's "Incidencias" tab — see the "Incidencias" tab section in
`../../../schema_forge/docs/generated-custom-windows/fiscal-models.md`.

**Semantics:** incidents are **replaced, not appended** — a second attempt with different AEAT
errors/warnings fully replaces the first attempt's rows, for both severities together. A
successful attempt (test or production) with no errors and no warnings always leaves the
declaration's incidents empty.

### Known gaps (deliberate follow-ups, not bugs)

1. **CSV / registry / justificante numbers are not persisted.** They are returned to the frontend
   in every successful response, but `ETGO_Fiscal_Decl` has no columns for them today — adding some
   would require `update.database`, which wasn't run as part of this change. A decision for later:
   add 3-4 nullable columns, or accept response-only delivery (current state).

2. ~~**PDF attachment (`attachJustificante`) is a best-effort no-op today.** `ETGO_Fiscal_Decl` has
   **no `AD_Tab` registered at all** (verified: zero rows in `AD_Tab` for its `AD_Table_ID` — it's
   a headless-only table with no Classic AD window), and `NeoAttachmentsHelper.getAttachManager()
   .upload(...)` requires a tab id to attach to.~~ — **RESOLVED (ETP-4456, 2026-07-28).** A new
   `AD_Window`/`AD_Tab` bound to `ETGO_Fiscal_Decl` now exists, so `attachJustificante`'s existing
   `NeoAttachmentsHelper.resolveTableId`/`resolveTabId` calls resolve successfully instead of
   finding nothing. No code in this handler changed — the fix is AD metadata only. This endpoint's
   own behavior around the attach step (never blocks/fails/rolls back the submission if it can't
   resolve) is unchanged and still applies as a defensive fallback. Full detail (the new
   `AD_Window`/`AD_Tab` ids, the frontend "Justificante" tab that surfaces the result, the still-
   outstanding `export.database` step, and the manual QA checklist): see the "Phase 2.1 —
   Justificante attachment fix" section in
   `../../../schema_forge/docs/plans/2026-07-15-ETP-4456-aeat-303-electronic-submission.md`.

Gap 1 above still mirrors the same "flag it, don't silently drop it" pattern used elsewhere in this
handler — see the code comment on `persistSuccessfulSubmission` for the in-source version of this
note.

## Other known, accepted gaps (not fixed, tracked in the plan)

- **BUG-2 (MEDIUM):** an unexpected non-`OBException` thrown from the AEAT call path (i.e. not
  caught by the existing `catch (OBException e)` around `submitProduction`/`submitValidation`)
  leaks the raw Java exception class name/message into the API error response body instead of the
  normal `{status, errorCode, errors[]}` shape. Same pre-existing pattern as the sibling entities
  `boxes`/`generate`/`modified` in this handler — accepted as-is; the frontend still degrades to a
  generic connection-error banner, just with a minor info leak visible in devtools.
- See the plan file for BUG-3 (frontend base64-download edge case) and the `AD_DATASET` checksum
  staleness follow-up (Classic side, Phase 1).

## Related endpoints in this window

| Method | Path | Handler |
|---|---|---|
| `GET` | `/fiscal303/boxes?year=&period=` | `Fiscal303BoxesHandler.handleBoxes` |
| `GET` | `/fiscal303/generate?year=&period=&tipo=` | `Fiscal303BoxesHandler.handleGenerate` |
| `POST` | `/fiscal303/submit?year=&period=&tipo=&id=` | `Fiscal303BoxesHandler.handleSubmit` (this doc) — POST-only; a GET is 405 |
| `GET` | `/fiscal303/incidents?id=` | `FiscalDeclCrudHandler.handleIncidents` — persisted AEAT errors (ETP-4456) |
| `GET` | `/fiscal303/modified?year=&period=&since=` | `Fiscal303BoxesHandler.handleModified` |
| `POST` | `/certificate` | `NeoCertificateHelper` — certificate storage used by this endpoint's production path |

Every `/fiscal303/*`, `/fiscal349/*` and `/fiscal390/*` route that takes a `period` answers `400`
when the code is not one the model accepts (`FiscalPeriodCodes`: `T1`–`T4` and `01`–`12`; `0A` for
the 390), and `422` with the translated text when the classic report rejects the data with an
`OBTL_Exception` whose text comes from `AD_Message` (`FiscalDispatchErrors.findValidation`, e.g. a
missing IBAN on `generate`, or a quarter or month without periods in the fiscal calendar). `submit`
answers these validations with `422` too, in its own error shape (`SUBMISSION_FAILED`). Anything else is a `500`.

Known exception: the 349 validation of a partner tax ID that is too long
(`AEAT349_BP_Length_TaxID`) still answers `500`. The report throws its text already translated under
the raw title `@Error@`, which is also how the reports raise internal failures, so
`findValidation` cannot tell it from one.

Frontend consumer: `../../../schema_forge/tools/app-shell/src/windows/custom/fiscal-models/models/303/AeatSubmitFlow.jsx`,
documented in `../../../schema_forge/docs/generated-custom-windows/fiscal-models.md`.

## Validation before a real presentation (ETP-5716)

With `testMode = false`, once every guard
has passed and the file is generated, the server first sends that same file to the validation
service (`FiscalAeatSubmissionSupport.validateBeforeSubmission`, 10 s connect + 30 s read; the
service's default timeouts are restored for the presentation):

| Validator | What happens |
|---|---|
| no errors (warnings allowed) | the presentation goes ahead, as before |
| errors (at least one) | **not presented**: `200` with the usual result shape, `status: "ERROR"`, `testMode: false`, `stage: "validation"`, the AEAT `errors`; they replace the declaration's AEAT incidents; nothing else changes (draft) |
| no answer, or an answer with neither a PDF nor an error | `FiscalAeatSubmissionSupport.PRESENT_WHEN_VALIDATOR_UNANSWERED` (`true`): present anyway. When `false`: `502`, `errorCode: "VALIDATION_UNAVAILABLE"`, `stage: "validation"` |
| a validator service failure: only `EV0` errors carrying an AEAT-side failure marker — "No existe información del modelo", "impresión OSGI", "jdbc/", "no disponible", "Error al generar el PDF", "error interno" (`FiscalAeatValidationOutcome.isAeatServiceFailure`, ETP-5716) | `NOT_VALIDATED` — treated as **no answer**, not as a rejection: with `PRESENT_WHEN_VALIDATOR_UNANSWERED = true` the presentation **goes ahead**, and PresBasicaDos still validates the file when it files it. No AEAT incident is stored (the previous ones are kept); the attempt row records outcome `not_validated`, error code `EV0`. Any other error — an `EV0` that names none of those causes, a marker under another code, or a real error next to it — is a rejection (row above) |

It writes its own attempt row (path `pre_submission_validation`); the presentation that follows
writes its `direct_submission` row. No PDF is attached for this validation. `testMode = true` is
unchanged, except for a validator service failure: a test-mode submit that gets it returns
`200 { status: "ERROR", testMode: true, errorCode: "NOT_VALIDATED", errors: [<the AEAT text>] }` and
stores no incident. An `EV0` service failure returned by the real filing service itself (PresBasicaDos):
it is `AEAT_UNAVAILABLE` instead (see the error table). Same rule as `/fiscal390/submit` — see
`aeat-390-endpoints.md` ("A validator service failure is not a rejection").

**`preValidation` on the presentation's answer (ETP-5716).** When a real presentation goes ahead
without a verdict from that validation — no answer, an answer with neither a PDF nor an error, or
a validator service failure (`PreSubmissionValidation.notValidated`) — its answer carries
`"preValidation": "NOT_VALIDATED"`, on success (`200 SUCCESS`) and on failure alike (`200 ERROR`
from PresBasicaDos, `502 SUBMISSION_FAILED`, `AEAT_UNAVAILABLE`, `AEAT_UNCONFIRMED`). An accepted validation, and test mode, leave the
field out. The front end says, next to the result, that the file was presented without being
validated first (`FiscalAeatSubmissionSupport.withPreValidation`).

Shared with `/fiscal390/submit`; attempt rows: `aeat-attempt-log.md`.
