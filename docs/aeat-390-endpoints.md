# AEAT Modelo 390 (annual VAT summary) — `/neo/fiscal390/*`

ETP-5716 — backend base of Modelo 390 in "Modelos Fiscales". Same architecture as Modelo 303
(`aeat-303-submit-endpoint.md`): a NEO built-in handler (`Fiscal390BoxesHandler`, routed by
`NeoBuiltInEndpointHandler`) on top of the classic module `org.openbravo.module.aeat390.es`.
The invoices (Facturas) tab is `GET /fiscal390/sources`; the AEAT telematic filing is
`POST /fiscal390/submit`; the preload from the year's Modelo 303s and the cuadre with them is
`GET /fiscal390/preload`; the incident rules are computed by `POST /fiscal390/validate` and
enforced by the `generate` / `submit` guards (see "Incidents").

## Routes

All routes require the "Modelos Fiscales" grant (Tax Report window, same gate as 303/349).

| Method | Path | Handler |
|---|---|---|
| `GET` | `/fiscal390/boxes?year=&period=0A[&<input>=…]` | box preview (`Fiscal390BoxesHandler`) |
| `GET` | `/fiscal390/generate?year=&period=0A[&<input>=…]` | TXT file (`Fiscal390GenerateSupport`) |
| `POST` | `/fiscal390/generate-validated?year=&period=0A&id=[&<input>=…]` | TXT file + the AEAT validator's answer about it (`Fiscal390FileValidationSupport`) |
| `GET` | `/fiscal390/sources?year=&period=0A[&box=&type=&tax=&q=&page=&pageSize=]` | Facturas tab (`Fiscal390SourcesSupport`) |
| `GET` | `/fiscal390/preload?year=&period=0A[&monthlyReturn=Y\|N]` | 303 preload + cuadre (`Fiscal390PreloadSupport`, `Fiscal390PreloadAggregator`) |
| `POST` | `/fiscal390/submit?year=&period=0A&id=` | AEAT telematic filing (`Fiscal390SubmissionSupport`) |
| `POST` | `/fiscal390/validate?year=&period=0A&id=` | recompute the rule incidents (`Fiscal390IncidentsSupport`) |
| `GET` | `/fiscal390/modified?year=&period=0A&since=` | shared invoice-change probe |
| `GET/POST/PUT/DELETE` | `/fiscal390/declarations` (= `/fiscal303/declarations`) | shared `FiscalDeclCrudHandler` |
| `GET` | `/fiscal390/incidents?id=` | shared `FiscalDeclCrudHandler` |

Declarations use `model: "390"`, `period: "0A"`.

### Errors

| Status | When |
|---|---|
| `400` | `period` is not `0A`; an input is not a number (message names it); `sources` with a non-numeric `box`/`page`/`pageSize` or `pageSize` outside 0–500 |
| `404` / `405` | unknown entity / wrong method (`generate` is GET-only; `generate-validated`, `submit` and `validate` POST-only) |
| `409` | `generate` / `generate-validated` when the latest declaration of the year is submitted (shared ETP-5438 guard) |
| `409 BLOCKING_INCIDENTS` | `generate` / `generate-validated` while a blocking rule holds — body `{ error: { status, code, message, incidents: [...] } }` (see "Incidents") |
| `409 DUPLICATE_ORDINARY` | `POST /declarations` of a 2nd ordinary 390 for the same org/year — see below |
| `422 INCOMPLETE_FISCAL_YEAR` | the exercise has no period for some month 1–12 in the fiscal calendar (`boxes`, `sources`, `generate`; see "Annual period") — body `{ error: { status: 422, code, message, year, missingPeriods: [1..12] } }` |
| `422` | a classic report validation (translated AD message, e.g. missing main IAE activity) |
| `422` | `generate` / `generate-validated` / `submit` (in its own error shape) when a tax with amounts has no box in the 390, i.e. a `NO_BOX` warning with a `rate`; the message names the taxes. It is the safety net of the blocking incident `NO_BOX`, which `generate` / `generate-validated` and a real `submit` report first (`409 BLOCKING_INCIDENTS`); a test-mode `submit` gets this one. Refused before calling classic, which has no setter for that rate and aborts. `boxes`, `sources` and `validate` keep working |
| `500` | no 390 tax report up to the year, any other failure |

## Annual period

`0A` maps to periods 1–12 of the fiscal year (`AbstractFiscalHandler.resolvePeriods`, constant
`ANNUAL_PERIOD`). If any month has no period the request fails — an annual declaration over an
incomplete calendar would under-report silently. `Tn` and month codes are unchanged.

The failure is structured (ETP-5716): `requireFullYear` throws `IncompleteFiscalYearException`
(year + missing months; its message, with the org id, goes to the log only), and
`AbstractFiscalHandler.handle` finds it anywhere in the cause chain and answers

```json
{ "error": { "status": 422, "code": "INCOMPLETE_FISCAL_YEAR",
             "message": "The fiscal year 2025 has no period for month(s) [1, …, 12] in the fiscal calendar. …",
             "year": 2025, "missingPeriods": [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12] } }
```

so the client explains it in its own language and points to the fiscal calendar. The same case
is the blocking incident `INCOMPLETE_FISCAL_YEAR` (see "Incidents") — which is what `generate` /
`submit` report first, through their `BLOCKING_INCIDENTS` guard — and, should `submit` reach the
file generation anyway, its failure JSON carries `errorCode = INCOMPLETE_FISCAL_YEAR`, `year`
and `missingPeriods` (status `422`). `preload` does not read the 390 calendar. The 303 / 349
paths answer a plain `422` with a translated text for a quarter or month without periods
(`FiscalDispatchErrors.noPeriods`); `modified` answers `modified: false`.

## Tax report resolution (year fallback)

`AEAT390_<year>_Y` when it exists, otherwise the latest `AEAT390_<YYYY>_Y` with `YYYY <= year`
(`AbstractFiscalHandler.findLatestTaxReport` / `pickLatestTaxReport`, generic, used only by 390):
active rows of the org or org `0`, key parsed with `^AEAT390_(\d{4})_Y$`, the DECLARED exercise
decides (never today's date), an inactive row never shadows an active one, on a tie the org's own
row wins over org `0`. **Product decision: there is no `AEAT390_2026_Y`; 2026 resolves to
`AEAT390_2025_Y` through this fallback — it is the normal path, not an edge case.** 303/349 keep
their exact-key lookups.

The resolved key is returned as `taxReport` in the boxes payload and therefore frozen in the
submission snapshot (`ETGO_Fiscal_Decl.submitted_snapshot`) — no DDL. Once submitted, `generate`
is refused, so a submitted declaration never regenerates with another class. Reverting a
declaration to draft clears its snapshot (existing behaviour), after which it resolves again.

## User inputs

The values the user types (compensations, territory percentages, monthly results, flags such as
`ISSUPPLEMENTARY`) are named by the classic `TaxReportParameter` search keys
(`390_Report_Tax_Parameters.xml`): `LIQANUAL_COMPENSATION`, `LIQANUAL_VAT_LAW_REGULARIZATION`
[658], `LIQANUAL_VAT_IMPORT` [659], `LIQANUAL_NoCurrentTypeBASE` [660],
`LIQANUAL_NoCurrentTypeAMOUNT` [661], `390INVESTMENT_REGULARIZATION` [63], `COMMON_TERRITORY`/`ALAVA`/`GUIPUZCOA`/`VIZCAYA`/`NAVARRA`
[87–91], `COMMON_TERRITORY_COMPENSATION` [93], `INGRESAR_01..12`, `DEVOLVER_01..12`,
`TOTAL_LASTPERIOD` [97], `TOTAL_LASTPERIOD_DEVOLVER` [98], `LIQANUAL_ENDCOMPENSATION` [662],
`390REAGYP` [101], `390USED_GOODS` [227], `390TRAVEL_AGENCY` [228],
`390OPSUJETASCONOSS` [127], `390OPSINTRAGRUPO` [128], `OPER_MONTHLYRETURN` [111],
`390FUEL_ADVANCE_PAYMENT` [112] (2026 layout and later only, see below).

`390OTHER_UEMENBER` (old box [112], *Entregas de bienes objeto de instalación o montaje en otros
Estados miembros*) is NOT read: box [112] is not part of the 2025 model (AEAT record design
DR390e2025), and classic only prints it from the obsolete 2015/2018 page-6 writers that
`AEAT390Report2021.generateTXTPage6` replaced. A stored value is ignored. The 2026 model
reintroduces a box [112] with a different meaning, read from the new key
`390FUEL_ADVANCE_PAYMENT` (see *Computed boxes*).

They are read from the latest declaration's `manualData.aeatInputs` (object key → string value,
decimal comma accepted) and, for `boxes`/`generate`, overridden by query parameters of the same
name. The submission snapshot is computed from the STORED inputs: the frontend must save
`manualData.aeatInputs` before (not in the same PUT as) the status change to submitted, because
the snapshot is taken before the PUT's `manualData` is applied.

### Server-side 303 preload (ETP-5716, AEAT PAR016)

The block-9 inputs the year's 303s determine (`INGRESAR_xx`, `DEVOLVER_xx`, [97], [98], [662],
[85]/[93], the territory percentages — `GET /fiscal390/preload` `inputs`), plus [63] (Σ 303 [43]) are applied **by the
backend** before computing anything — `boxes` (screen and list auto-compute), `generate`,
`submit` (file and snapshot), `validate` / the guards (incidents) and the live snapshot payload —
so none of them depends on the client having saved the preload, as the 303 / 349 compute from
live data. `Fiscal390BoxesHandler.withServerPreload` → `Fiscal390PreloadAggregator.applyPreload`,
the same rule as the frontend's `applyPreload390`: an input the user has not overridden —
absent / blank, or still equal to `manualData.aeatPreloaded[key]` — takes the current 303 value
(zero clears it); a value the user set wins, an explicit zero with no preloaded entry included,
and a preloaded value the user cleared stays cleared. A year without 303s, or a preload that
cannot be read (logged), leaves the inputs as they are; the blocking `BLOCK9_*` incidents are the
safety net. Precedent: a draft saved while the year had no 303 kept an empty block 9 and its
`aeatPreloaded: {}`, the 303s were submitted afterwards, and the filed 390 was rejected with
`PAR016`. Cost: every such request aggregates the year's 303s (a draft 303 is computed live) —
once per request: `Fiscal390BoxesHandler.aggregatePreload` / `computePayload` are memoised for
the duration of the dispatch (`withRequestMemo`), so the inputs, the incidents, the guards and
the snapshot of one `generate` / `submit` / `validate` share one aggregation and one payload per
input set.

## `GET /fiscal390/boxes` response

```json
{
  "boxes":   { "5": "1500.00", "6": "315.00", "47": "339.68", "84": "260.00", "...": "..." },
  "summary": { "accrued": "[47]", "deductible": "[64]", "result": "[65]", "annualResult": "[86] or [94]" },
  "mode":    "liquidation | territory",
  "taxReport": { "searchKey": "AEAT390_2025_Y", "layoutYear": 2025, "fallback": true },
  "inputs":  { "LIQANUAL_VAT_IMPORT": "40" },
  "warnings": [ { "code": "UNSUPPORTED_RATE | NO_BOX", "parameter": "VAT_PURCHASE_NORMAL", "rate": "3.00", "taxes": "names, NO_BOX with a rate only" } ],
  "invoiceBoxes": [ 3, 4, 5, 6, 33, 34, 99 ]
}
```

`invoiceBoxes` lists the boxes filled from invoices (not the derived/echoed ones): the boxes the
Facturas tab can list lines for ("Ver facturas" in the Casillas tab).

Box keys are AEAT box numbers without leading zeros. Amounts are 2-decimal strings.

### How the boxes are computed

`Fiscal390BoxesCalculator` walks the classic configuration exactly like
`AEAT390CashVATReadyReport.exploreRegGeneralGroups/exploreTaxableAmountGroups` — groups
`VAT_SALES`, `VAT_PURCHASE`, `VOLUME_OPERATIONS`, `SPECIFIC_OPERATIONS`; each output parameter's
taxes; split by rate when `aeat390Issplit` (+ element total when `aeat390Istotal`); amounts from
classic `AEAT390CashVATReadyCalculationsHelper.calculateAmounts` (posted invoices of the 12
periods, cash-VAT merge). Each figure goes to its box through `Fiscal390BoxLayout`, a table of
bean path → box extracted mechanically from the classic TXT writers (2015–2025). The reference
data's own box lists are metadata only (and contain a typo: "662" for box 632).

Unlike classic, an unsupported tax rate does not abort: it is reported as `UNSUPPORTED_RATE`
and left out; a supported rate the form does not print for that element is `NO_BOX` (kept in the
totals). Both would make the classic file generation fail or differ — show them to the user.

A `NO_BOX` with a `rate` means that the file cannot be generated. That only holds from the 2014
design on, whose beans the layout describes: the 2012 and 2013 beans have setters for rates it does
not know (8 %, 18 %), so for a `layoutYear` before 2014 the payload carries the `NO_BOX` without
`rate` and `taxes`, once per parameter (`Fiscal390BoxesCalculator.warningsFor`), and the file is
neither blocked nor refused up front. A rate those beans have no setter for either (such as 0 %)
still makes the classic report abort, and the answer is a `500`.

### Computed boxes (`Fiscal390DerivedBoxes`, the single place)

Classic computes these on the bean or while writing TXT page 6
(`AEAT390Report2014`, `AEAT390Report2021.generateTXTPage6`):

```
[47] = [34] + Σ recargo-equivalencia cuotas + [44]   (only the RE cuotas when [34] is empty)
[64] = Σ deductible cuotas (split element Total cuota, non-split element cuota) + [63] + [661]
[65] = [47] − [64]
liquidation mode (no territory percentage):
  [84] = [65] + [658]
  [85] = LIQANUAL_COMPENSATION (only when ≥ 0.01)
  [86] = [84] + [659] − LIQANUAL_COMPENSATION − [112]
territory mode (any of [87]–[91] > 0):
  [84] = [65] + [661] + [658]    (classic does not take [661] off this slot)
  [92] = round2([84] × [87] / 100), HALF_UP
  [94] = [92] + [659] − [93] − [112]
[95] = Σ INGRESAR_01..12      [96] = Σ DEVOLVER_01..12 (only with ISMONTHLYRETURN = 'Y';
                                otherwise ignored, also by the block-9 rules — classic
                                AEAT390_MonthlyReturn_Check)
[108] = [99]+[653]+[103]+[104]+[105]+[110]+[125]+[126] − [106] − [107]
        + [127] + [128] + [101] + [227] + [228]
```

[661] (*cuotas deducibles en virtud de resolución administrativa o sentencia firmes con tipos no
vigentes*) is not in classic's bean totals (`SumDeducciones`, `ResRegGeneral`): the TXT writer
adds it to [64] and takes it off [65] while printing page 4 (`AEAT390Report2018.generateTXTPage4`)
and takes it off the liquidation [84]/[86] while printing page 6
(`AEAT390Report2021.generateTXTPage6`). The preview reproduces what the file prints, so in
liquidation mode [84] = [65] + [658] holds.

[63] (*regularización de bienes de inversión*, `390INVESTMENT_REGULARIZATION`) is a manual input:
it depends on the prorrata of the acquisition years (arts. 107–110 LIVA), which Etendo does not
keep, so it is never calculated. It can be negative. Unlike [661], classic puts it on the bean
(`AEAT390Report2014.generateOperacionesRegimenGeneral` → `RegularizInversiones` and
`SumDeducciones`), so it is part of `ResRegGeneral` and reaches [64], [65] and both the liquidation
and the territory [84] with no quirk. The TXT prints it on page 4 (`AEAT390Report2018
.generateTXTPage4`, [63]; position 625 of the 2025/2026 design). This key has no
`TaxReportParameter` in the classic reference data: the classic launcher never sends it and
classic keeps printing 0 there; GO sends it from `manualData.aeatInputs`.

[112] (*pago a cuenta atribuible a la Administración del Estado deducido en el ejercicio por
entregas de gasolinas, gasóleos y biocarburantes*, `390FUEL_ADVANCE_PAYMENT`) is a manual input of
the 2026 design (DR390e2026): it comes from modelo 319, which Etendo does not keep. It cannot be
negative (`boxes`/`generate` answer 400; classic `AEAT390Utility.getFuelAdvancePayment` throws).
`AEAT390Report2026.generateTXTPage6` prints it only in the active block — page 6 position 81 in
liquidation mode, 225 in territory mode, the other one 0 — and takes it off that block's result
([86] at 98, [94] at 242); page 1 position 133 is `1` when it is greater than zero, `2`
otherwise. Earlier report classes never read the key, so the preview drops it when the resolved
tax report's `layoutYear` is before 2026 (`Fiscal390DerivedBoxes.dropInputsNotInExercise`). Like
[63], it has no `TaxReportParameter` in the classic reference data.

Classic quirks with [661] in territory mode:
- the territory [84] (and so [92]/[94]) is printed from `Administraciones.SumResultados`, which
  never subtracts [661], so the file shows [84] = [65] + [661] + [658]. The preview shows the same
  value (screen = file); it is a classic inconsistency, not a GO formula choice.
- not reproduced: the TXT also prints the liquidation-section [84]/[86] slots as `0 − [661]`; the
  preview only reports the territory [84].

## `GET /fiscal390/sources` — the Facturas tab

The invoice-tax lines behind the invoice boxes. **Not a second query**: the same
`Fiscal390BoxesCalculator` walk runs, but each figure is built from the lines classic
`calculateAmounts` adds to its CSV object (`AEAT390CSV.addAEAT390CSVLine`, overridden in memory by
`Fiscal390SourcesSupport.CapturingCsv`) — the per-line, already signed and rounded amounts classic
sums into that figure. `Engine.placed(parameter, taxes, baseBox, cuotaBox)` (no-op for the boxes
endpoint) then attributes those lines to the boxes the figure landed in. Consequences:

- **for each box, the sum of `boxAmounts[box]` over its rows equals the box value** (acceptance
  criterion; `Fiscal390SourcesSupportTest#testPerBoxSumsEqualCalculatorBoxValues`);
- inclusion is classic's: posted invoices of the 12 periods with accounting facts — normal,
  negative, reversal and credit-memo lines, cash-VAT lines per payment;
- a line whose figure feeds no box (zero, `UNSUPPORTED_RATE`, negative volume base, `NO_BOX`) is
  not listed; derived boxes ([47], [64], [65], [84]…[108]) have no lines.
- a foreign-currency line converts its base and its cuota to euros separately (the invoice's own
  rate, else the general one) and rounds each to the **nearest** cent
  (`AEAT390Utility.roundLineAmount`, HALF_UP, aeat390 module). Rounding UP, as classic did before
  ETP-5716 QA (CAL-F1), put the cuota one cent above base × rate and above the 303 for the same
  invoice, which surfaced as a false `DIFF_303` / blocking `BLOCK9_MISMATCH`.

Query parameters (all optional besides `year`/`period`): `box` (AEAT box number), `type`
(`accrued` | `deductible` — the row's `sides`, see below; `sales` | `purchase`, from the
invoice's `isSOTrx`, still accepted), `tax` (`C_Tax_ID`), `q` (case-insensitive
substring of document number, business partner or tax name), `page` (1-based, default 1),
`pageSize` (default 50, max 500, `0` = every row — used by the CSV export).

```json
{
  "rows": [ {
    "id": "<C_InvoiceTax_ID>[#n]", "invoiceTaxId": "…", "invoiceId": "…", "ref": "F001",
    "date": "2026-01-15", "accountingDate": "2026-01-15", "type": "sales | purchase", "sides": ["accrued", "deductible"],
    "party": "Acme", "docType": "AR Invoice", "taxId": "…", "tax": "IVA 21%", "rate": "21",
    "base": "1000.00", "vat": "210.00", "total": "1210.00",
    "boxes": "5,6,33,34,99", "boxAmounts": { "5": "1000.00", "6": "210.00", "33": "1000.00", "34": "210.00", "99": "1000.00" }
  } ],
  "count": 128, "page": 1, "pageSize": 50,
  "totals": { "base": "…", "vat": "…", "total": "…", "box": "<sum of boxAmounts[box]; only with box=>" },
  "boxes":  { "5": "1400.00", "6": "294.00", "…": "…" },
  "taxes":  [ { "id": "…", "name": "IVA 10%", "rate": "10" } ],
  "submitted": false
}
```

One row per `C_INVOICETAX` line (a line is usually counted by several parameters — rate box,
element total, volume box; an intra-EU acquisition on both the accrued and the deductible side —
and lists every box it feeds). Should a line be counted with different amounts by different
parameters, it gets one row per distinct amount (`id` suffixed `#2`, …). `totals` are over every
filtered row, not just the page; `boxes` and `taxes` are unfiltered (box chips and the Impuesto
filter). Inputs (`manualData.aeatInputs`) do not affect invoice boxes, so they are not read.

**Submitted declarations** — consistent with Modelo 303, whose snapshot keeps only the
`sourceCount` of its per-invoice drilldown: once the latest declaration of the year is submitted
with a snapshot, the endpoint answers `submitted: true` with no rows (a live list could no longer
add up to the frozen boxes). The frontend shows the "per-invoice detail is not kept" note.

**`sides`** (ETP-5716, the Facturas tab's "Tipo", as the 303's "IVA Devengado" / "IVA
Deducible"): the side(s) of the declaration the row's boxes belong to — `accrued` when a
`VAT_SALES` figure placed it, `deductible` when a `VAT_PURCHASE` one did, both for an intra-EU
acquisition ([26]-type devengado and [57]-type deducible boxes of the same line, one row). A row
that only feeds volume / specific-operation boxes takes its invoice's side (sale → accrued,
purchase → deductible). `Fiscal390SourcesSupport.sidesOf`.

## `GET /fiscal390/generate`

Reflective call of the resolved report's `javaClassName` (`OBTL_TaxReport_I
.generateElectronicFile`), like 303, with every input forwarded verbatim plus `FileName`.
Classic 390 returns `{"fileName", "files": Set<File>}` (TXT, informative CSV, XML when
`GenerateXML = Y`) instead of 303's `"file"`: the `.txt` is read (classic writes UTF-8), every
returned temp file is deleted, and the content is served through the shared
`writeGeneratedFile` in ISO-8859-1. Download name `390_0A_<exercise>.txt` — never derived from the
report name, which carries the layout year. Response headers `X-Fiscal-Tax-Report` and
`X-Fiscal-Layout-Year` report the resolved report.

## `POST /fiscal390/generate-validated` — the file, validated by the AEAT before download

What "Generar fichero 390" calls (ETP-5716). Same guards and same file as `GET generate`
(`409` submitted, `409 BLOCKING_INCIDENTS` — which is also how an incomplete fiscal year is
answered, as the blocking incident `INCOMPLETE_FISCAL_YEAR` of the guard; a `422` only if the
generation itself still fails on the calendar), plus `id` — the
declaration (`400` missing, `404` not a 390 of this client/org/exercise). The generated file is
sent to the AEAT validation service (`AEAT303SubmissionService.submitValidation`, MODELO 390 —
the one `submit` uses in test mode; no certificate) and returned **whatever the validator says**:

```json
{ "fileName": "390_0A_2025.txt", "fileBase64": "<ISO-8859-1 bytes>", "taxReport": "AEAT390_2025_Y",
  "layoutYear": 2025,
  "validation": { "path": "download", "testMode": true,
                  "outcome": "accepted | rejected | connection_failure | not_validated",
                  "errorCodes": ["PAR016"],
                  "errors": [{ "code": "PAR016", "message": "…" }], "warnings": [] } }
```

| `outcome` | Meaning | Incidents |
|---|---|---|
| `accepted` | the AEAT answered, no error | the AEAT incidents (`AEAT-<code>`) are cleared; its warnings (`avisos`) are stored as warning incidents |
| `rejected` | the AEAT answered with errors | replaced by this answer's errors (block) and warnings (warn) |
| `connection_failure` | an `IOException` reaching the validator (timeout, refused, unknown host) | untouched |
| `not_validated` | any other failure (e.g. an answer that is not the validator's JSON, or one that is neither accepted nor carries an error) | untouched |

**A validator service failure is not a rejection (ETP-5716).** The validator (ServValiDos) answers
`EV0` when it cannot build an answer on its side, e.g. while the AEAT has not loaded an exercise:
`EV0 - Error al obtener la respuesta de la impresión OSGI... Error al cargar el modelo: No existe
información del modelo: 390, 2026...`, or when one of its own resources is down (seen live on
prewww2): `EV0 - Error al obtener la respuesta de la impresión OSGI... Conexión a
jdbc/Conexion_Oracle no disponible... Error al generar el PDF`. Both are statements about the AEAT
service, not about the file. `FiscalAeatValidationOutcome.isAeatServiceFailure` matches them by
code AND text: every error must be code `EV0` (any case) AND carry at least one AEAT-side failure
marker — "No existe información del modelo", "impresión OSGI", "jdbc/", "no disponible" (e.g.
"Conexión … no disponible", "servicio no disponible"), "Error al generar el PDF" or "error
interno" (case-insensitive; accent plain, missing or mis-decoded). Such an answer is
`not_validated`: the file is downloaded with the "could not be validated" notice, no AEAT incident
is stored (the previous ones are kept) and the attempt row records outcome `not_validated` with
error code `EV0`. An `EV0` that names none of those causes, a marker under any other code (a
field/format error such as `PAR016`), or a real error next to a service failure keeps the answer
`rejected`. The same rule applies to the 303 and 390 submit paths: a **test-mode** submit
("Validar sin presentar") with that answer returns 200 `{ status: "ERROR", testMode: true,
errorCode: "NOT_VALIDATED", errors: [<the AEAT text>] }` and stores no incident; the validation that
precedes a **real** presentation treats it as "no answer", so the presentation follows
`PRESENT_WHEN_VALIDATOR_UNANSWERED` (goes ahead). The same rule applied to the answer of the real
filing service itself (PresBasicaDos) is `AEAT_UNAVAILABLE`, see "Filing service unavailable" below. The presentation that goes ahead without a verdict —
a validator service failure or no answer at all — answers with `"preValidation": "NOT_VALIDATED"`, on
success and on failure alike (`200 SUCCESS` / `200 ERROR` / `502 SUBMISSION_FAILED` /
`AEAT_UNAVAILABLE` / `AEAT_UNCONFIRMED`); an accepted
validation, and test mode, leave the field out (`FiscalAeatSubmissionSupport.withPreValidation`,
shared with `/fiscal303/submit`).

**Validation PDF.** An `accepted` answer carries the validator's draft PDF. It is attached to
the declaration as `VALIDACION-390-<year>-0A.pdf`, as proof that the file was validated — it is not a filing
receipt. Each accepted validation replaces the previous `VALIDACION-` attachment: exactly one
remains, with the newest content (`FiscalAeatSubmissionSupport.replaceAttachedPdf`, exact name
match — plus the earlier name `VALIDACION-justificante-390-<year>-0A.pdf`, so both never coexist;
the `TEST-` attachment and the real justificante are never touched). The classic
`AttachImplementationManager.upload` overwrites IN PLACE a row of the record with the same file
name, so that row is kept and receives the new content (deleting it after the upload is what
used to leave the declaration with no PDF); extra rows of the same name are removed before the
upload, rows of the earlier name only after it is stored. A failed upload leaves the previous
PDF of the earlier name; the in-place overwrite of a same-name row is the classic manager's own
write, not wrapped in a transaction of this module. Any other outcome, or an accepted answer without PDF,
attaches nothing and leaves the existing one. Best-effort: a failure is logged and changes
neither the outcome nor the download.

The validation never fails the request and never delays it indefinitely: the classic service is
used with `withTimeouts(10 s connect, 30 s read)` (its interactive defaults are 30 s / 120 s) and
every exception becomes an unanswered outcome. `FiscalAeatValidationOutcome` is the single value
of an attempt (path, test mode, outcome, AEAT error codes without free text) and
`Fiscal390FileValidationSupport#recordOutcome` the single place it is handed to. Like every AEAT
attempt, an answer REPLACES the previous AEAT incidents; every attempt, answered or not, also
leaves a row in the append-only attempt log (`ETGO_Fiscal_AEAT_Attempt`, path `download` — see
`aeat-attempt-log.md`).
`GET generate` is unchanged: the file only, no validation, no write.

## `POST /fiscal390/submit` — AEAT telematic filing

Every call that reaches the AEAT — an answer or a connection failure (`502 AEAT_UNAVAILABLE` /
`AEAT_UNCONFIRMED` / `SUBMISSION_FAILED`) —
leaves a row in the append-only attempt log (`ETGO_Fiscal_AEAT_Attempt`): path
`direct_submission`, or `manual_validation` in test mode. The guards below write none. See
`aeat-attempt-log.md`.

**Validation before a real presentation (ETP-5716).** With `testMode = false`, once every guard
has passed and the file is generated, the server first sends that same file to the validation
service (`FiscalAeatSubmissionSupport.validateBeforeSubmission`, 10 s connect + 30 s read; the
service's default timeouts are restored for the presentation):

| Validator | What happens |
|---|---|
| no errors (warnings allowed) | the presentation goes ahead, as before |
| errors (at least one) | **not presented**: `200` with the usual result shape, `status: "ERROR"`, `testMode: false`, `stage: "validation"`, the AEAT `errors`; they replace the declaration's AEAT incidents; nothing else changes (draft) |
| no answer, or an answer with neither a PDF nor an error | `FiscalAeatSubmissionSupport.PRESENT_WHEN_VALIDATOR_UNANSWERED` (`true`): present anyway. When `false`: `502`, `errorCode: "VALIDATION_UNAVAILABLE"`, `stage: "validation"` |
| a validator service failure: only `EV0` errors carrying an AEAT-side failure marker ("No existe información del modelo", "jdbc/… no disponible", "Error al generar el PDF"…) | treated as **no answer** (row above), not as a rejection; any other error next to it keeps it a rejection — see "A validator service failure is not a rejection" |

It writes its own attempt row (path `pre_submission_validation`); the presentation that follows
writes its `direct_submission` row. No PDF is attached for this validation. A presentation that went
ahead without a verdict answers with `"preValidation": "NOT_VALIDATED"`. `testMode = true` is
unchanged, except for a validator service failure (`200`, `errorCode: "NOT_VALIDATED"`, no
incident stored). Same rules as `/fiscal303/submit` (`aeat-303-submit-endpoint.md`).

Request body (JSON): `{ testMode, idi, presenterNif, presenterName }` — the same shape as
`/fiscal303/submit` (see `aeat-303-submit-endpoint.md`), without `nrc`: a 390 is informative (the
payment was settled by the last 303), so it is never sent.

The AEAT protocol is the classic one, reused, not copied: `AEAT303SubmissionService` (module
`org.openbravo.module.aeat303.es`) speaks the generic direct-presentation services, and its
`ProductionSubmissionRequest.Builder#modelo` / `submitValidation(modelo, …)` select the model —
here `MODELO = 390`, `PERIODO = 0A`, `NRC = ""`. Endpoints, mutual TLS with the organization
certificate (`ETSG_Certificate`), `FIR = FirmaBasica`, response parsing and the justificante PDF
download are identical to 303. `ETSG_ForceTestMode = Y` on the client routes a production call to
the AEAT test environment (`prewww1.aeat.es/.../PresBasicaDos`), exactly like 303.

Flow of a production filing:

1. Guards: `id` present (`400`); the declaration exists, belongs to the client and to the org
   declarations are stored under, is a 390 of `year` (`404`). Then, each answered with the
   submission-failure JSON of 303 (`status: "ERROR"`, `errorCode`):

   | Status | `errorCode` | When |
   |---|---|---|
   | `409` | `ALREADY_SUBMITTED` | status is in the submitted family — correct it with a substitute |
   | `409` | `BLOCKING_INCIDENTS` | a blocking RULE holds for the STORED inputs — evaluated fresh, never from the stored rows (see "Incidents"); the answer carries `incidents` |
   | `400` | `MISSING_PRESENTER` | `presenterNif` / `presenterName` blank — the only one of these guards that also applies to `testMode = true` (DIR-04, ETP-5716) |
   | `409` | `NO_CERTIFICATE` | the organization has no stored certificate (text: `ETGO_FiscalSubmitNoCertificate` in the request language, ETP-6158) |
   | `422` | `INCOMPLETE_FISCAL_YEAR` | the file could not be generated because the calendar lacks periods; also `year`, `missingPeriods` |
   | `500` | `SUBMISSION_FAILED` | the file could not be generated |
   | `500` | `SNAPSHOT_FAILED` | the figures could not be frozen — nothing was sent to the AEAT |
   | `502` | `SUBMISSION_FAILED` | non-JSON answer, or any other failure of the AEAT call that is not a connection one |
   | `502` | `AEAT_UNAVAILABLE` | real filing (`testMode = false`) that failed in the connect phase — refused, unknown host, no route, TLS handshake, "Connect timed out": it never reached the AEAT — see "Filing service unavailable" |
   | `502` | `AEAT_UNCONFIRMED` | real filing sent but unanswered — read timeout, reset after sending, or any transport failure that cannot be placed in the connect phase: the AEAT may have it — see "Filing service unavailable" |
   | `200` | `AEAT_UNAVAILABLE` | real filing answered only with the filing service's own outage (`EV0` + a service-failure marker); `errors` carries the AEAT text |

   **Filing service unavailable (ETP-5716).** A real presentation that reached an AEAT filing
   service failing on its side — no answer, or only `EV0` errors with a service-failure marker
   (`FiscalAeatValidationOutcome.isAeatServiceFailure`, the validator's rule;
   `FiscalAeatSubmissionSupport.isFilingServiceFailure`), or a connect-phase failure
   (`classifyFilingNoAnswer` → `NOT_SENT`) — is no verdict about the declaration: `errorCode: AEAT_UNAVAILABLE` (`status: ERROR`, `testMode:
   false`), the declaration stays a draft, **no AEAT incident is written** (the previous ones are
   kept: nothing new was judged) and the attempt row is `not_validated` (code `EV0`) or
   `connection_failure`. `preValidation` still applies. The front end shows it amber ("the AEAT
   service is not available, try again later"), never as AEAT errors. A genuine rejection (any
   real error code, or a service failure next to one) keeps today's behaviour: `200 ERROR`, red,
   incidents stored, draft. Shared with `/fiscal303/submit`.

   **Sent but unanswered (review W1).** A transport failure AFTER the request may have left —
   read timeout, reset/EOF after sending, or any `IOException` that is not a connect-phase one
   (`classifyFilingNoAnswer` → `UNCONFIRMED`; the outermost `IOException` of the cause chain
   decides, full rule in `aeat-303-submit-endpoint.md`) — answers `502 AEAT_UNCONFIRMED`: the
   AEAT may have registered it, so the user is never told to simply retry. Draft, no incident,
   attempt row `connection_failure` (the closest existing outcome). The front end shows an amber
   "Presentación sin confirmar" banner: check the AEAT Sede; if it appears as filed, register it
   through "Registrar presentación", otherwise send it again.

2. The file is generated server-side from the declaration's **stored** `manualData.aeatInputs`
   (never from the request): the frontend saves pending changes before opening the flow, so the
   filed file, the snapshot and what the user saved are the same inputs.
3. The submission snapshot is computed from those inputs and validated against the column
   BEFORE the AEAT call (ETP-5438 rule).
4. AEAT accepts (`200`, `status: "SUCCESS"`): one commit stores `status = submitted_ack`,
   `submissionMethod = aeat_telematic`, `fileName = justificante-390-<year>-0A.pdf`, the snapshot,
   `manualData.submission` (below) and attaches the justificante PDF to the declaration.
5. AEAT rejects (`200`, `status: "ERROR"`, `errors[]` as returned by the AEAT, code included):
   the declaration stays a draft; only its AEAT incidents change (below).

**AEAT incidents.** Like 303, every attempt that reaches the AEAT — validation and production,
accepted or rejected — replaces the declaration's AEAT incidents with the returned `errors`
(`block`) and `warnings` (`warn`), committed with the rest of the write; a clean answer leaves
none. They are coded `AEAT-<AEAT code>` (`FiscalDeclCrudHandler.AEAT_INCIDENT_CODE_PREFIX`,
`replaceAeatIncidentsNoCommit`), which does two things:

- only `AEAT-…` rows are replaced, so the model's own rule incidents are kept;
- they never block: the `BLOCKING_INCIDENTS` guard evaluates the rules (never the stored rows) and
  the page's Generar / Presentar gate counts only rule incidents, so a stored AEAT error does not
  block the retry that fixes it. This is the same outcome as 303, which stores AEAT errors with the
  raw code and does not gate its filing on stored incidents at all. 303 keeps the raw code and
  `replaceIncidentsNoCommit` (unchanged).

The rule recompute (`replaceRuleIncidentsNoCommit`, "Incidents" below) is the mirror: it replaces
every row that is NOT `AEAT-…`, so the last AEAT answer survives it. Test mode (`testMode: true`, ServValiDos with
`MODELO = 390`) never changes the declaration itself; a returned draft PDF is attached as
`TEST-justificante-390-<year>-0A.pdf`.

The response is the 303 shape (`status`, `testMode`, `csv`, `presentationDate`,
`registryNumber`, `justificanteNumber`, `pdfBase64`, `pdfDownloadFailed`, `errors`, `warnings`)
with `declarationData = { fiscalYear, period, declarationType, resultAmount }` (`resultAmount` =
the snapshot's `summary.annualResult`, production only). The JSON builders and the PDF attachment
are shared with 303 in `FiscalAeatSubmissionSupport`.

### `manualData.submission`

The filing data of a submitted 390, shown in the "Presentación en la AEAT" card:

```json
{ "method": "aeat_telematic" | "manual", "presentationDate": "…", "justificante": "3901234567890",
  "csv": "…", "registryNumber": "…", "user": "…", "submittedAt": "2027-01-15T09:20:30Z" }
```

Written by the backend on a telematic filing (`user` = the session user's name). On "Registrar
como presentada" the frontend writes it (justificante, date, user; no CSV) with a `PUT
manualData`, and only then sends the status `PUT` — the same status and method as the 303/349
manual registration: `submitted_ack` + `manual_ack` when the justificante PDF is attached,
`submitted` + `manual_no_receipt` otherwise. The two are never the same request (see "User
inputs"). A manually registered 390 can therefore be reactivated ("Reactivar declaración"); a
telematic one (`aeat_telematic`) cannot (`rejectTelematicReactivation`).

### Substitute declaration

"Crear declaración sustitutiva" on a submitted 390 is a plain `POST /declarations` with
`type: "com"` (allowed next to the ordinary, see below) followed by a `PUT manualData` that copies
the inputs and sets `identification = { sustitutiva: true, formerStatement: <13-digit
justificante> }` plus the classic flags (`ISSUPPLEMENTARY = Y`, `SUPPLEMENTARYNO`). A draft of the
exercise already existing answers `409` (shared ETP-5272 guard).

### Live test against the AEAT test environment

Never run against production while developing. With the user's test certificate stored for the
organization (Fiscal Configuration → Digital certificate) and the client preference `ETSG_ForceTestMode =
Y`, a production filing goes to `prewww1.aeat.es`. "Validar sin presentar" uses ServValiDos
(`prewww2.aeat.es`, no certificate). Unit tests mock `AEAT303SubmissionService`
(`Fiscal390SubmissionSupportTest`); nothing in the suite reaches the network.

## `GET /fiscal390/preload` — preload from the 303s and the cuadre

The Modelo 303 self-assessments of the exercise, the 390 inputs they determine and the result the
390 should reach to agree with them. Read-only, nothing is stored: the frontend applies the
values to `manualData.aeatInputs` (only to the inputs the user did not change) and records them in
`manualData.aeatPreloaded` (origin "Modificado" / Restaurar).

### Which 303s, which boxes

- **Declarations:** every `ETGO_Fiscal_Decl` with `model = 303` of the org (the org declarations
  are stored under, `declarationOrgId`) and year. Per period the latest **submitted** one wins
  (highest `DECL_SEQ`); a period with none submitted uses its latest draft. `superseded` counts the
  other declarations of the period.
- **A submitted 303 wins over an overlapping draft of the other periodicity (ETP-5716):** a
  period winner that is a draft and covers any month a submitted winner covers (a monthly draft
  `01` under a submitted `T1`, a draft `T1` over a submitted `01`) is ignored entirely
  (`Fiscal390PreloadAggregator.draftsCoveredBySubmitted`): it adds no figure, no [78], no [112],
  does not appear in `declarations`, is not computed live, and is reported once as
  `DRAFT_303_IGNORED` (`periods` = the ignored drafts) instead of `DRAFT_303`. Before this, a
  quarterly year with T1–T4 submitted plus a monthly draft `01` counted January twice
  (`INGRESAR_01` on top of T1's `INGRESAR_03`) and turned the year `monthly`. A draft of months
  no submitted 303 covers still counts, with `DRAFT_303`. The rule lives in `aggregate`, so the
  preload, the server-side preload of `generate` / `submit` and the incidents (all through
  `aggregateYear`) apply it alike. Left as they are, by user decision: a submitted `T1` together
  with a submitted `01` (both count), and a draft `T1` together with a draft `01` with nothing
  submitted (both count) — the rule only settles submitted against draft.
- **Boxes of a period:** submitted with a submission snapshot → the frozen `boxes`
  (`source: snapshot`); draft, or a legacy submitted one without snapshot → computed live like
  `GET /fiscal303/boxes` (`source: live`, one classic compute per period). Either way the
  declaration's `manualData.manualOverrides` go on top and the 303 derivation runs
  (`Fiscal390PreloadAggregator.effectiveBoxes`, the Java port of the frontend
  `applyOverrides` + `recomputeDerivedBoxes`: 45, 46, 64, 66 = 64 × 65 %, 69 = 66 + 77 − 78 + 68 +
  108, 71 = 69 − 70 + 109 − 112; boxes 70/77/78/109/110/111/112 floored at 0). A live compute that fails
  (e.g. no 303 tax report) leaves that period out with `source: error` and `COMPUTE_FAILED`.
- **Figure of a period = [69] − [112]**, not [71]: a rectificativa subtracts in [70] what the
  replaced declaration declared, so [69] is the period's full result after its compensation [78];
  [112] (*pago a cuenta de entregas de gasolinas, gasóleos y biocarburantes*, sum of box 36 of the
  modelos 319, 2026 design on, `303FUEL_ADVANCE_PAYMENT` in `manualOverrides[112]`) is what the
  303 deducted from it on top. For an ordinary 303, [70] = [109] = 0 and [69] − [112] = [71]; a 303
  without [112] (every one before 2026) counts 0. [112] exists only for a MONTHLY 303 of periods
  02–12 (DR303e26v101 page 3 [112] Nota 2): `effectiveBoxes` drops a [112] stored on a quarter, on
  `01` before 2027 (saved before the rule; from the 2027 design a January carries [112], ETP-6871)
  or on a 303 of an exercise before 2026, so it is taken off neither [71] nor the figure and does not
  enter Σ[112] — the 303 screen and its file drop it the same way. `tipo_declaracion` (`manualData.identification`)
  tells a credit to compensate from a refund. In the mapping below, "[69]" is this figure.
- **Periodicity / missing periods:** monthly when the year has any counted monthly 303, else
  quarterly. A draft overlapping a submitted 303 is already left out, so it cannot flip the year;
  a monthly draft of months no submitted 303 covers does make it monthly, so a mid-year switch
  still reports the month nobody declared (submitted T1, T2 + drafts 07, 09–12 → `08`). A
  quarter covers its three months, so a year that switched to monthly is not short. The periods
  not covered are `missingPeriods` (+ `MISSING_303`).

### 303 → 390 mapping

| 390 input (box) | From the 303s | Justification |
|---|---|---|
| `INGRESAR_<mm>` (Σ = [95]) | [69] > 0 of the period, in its closing month (T1 → 03 … T4 → 12) | AEAT [95]: "suma de las cantidades a ingresar … de las autoliquidaciones periódicas del ejercicio", including deferred or unpaid ones. Classic only has per-month inputs and only their sum is filed |
| `DEVOLVER_<mm>` (Σ = [96]) | [69] < 0 with tipo `D`/`V`/`X`, only when `monthlyReturn` | AEAT [96]: refunds requested by declarants in the monthly refund register, the last period included. Classic rejects `DEVOLVER_xx` without `ISMONTHLYRETURN` (`AEAT390_MonthlyReturn_Check`) |
| `TOTAL_LASTPERIOD` [97] | \|[69]\| of the LAST period (T4/12) when it is a credit (tipo not `D`/`V`/`X`) | AEAT [97]: "si el resultado de la última autoliquidación fue a compensar" |
| `TOTAL_LASTPERIOD_DEVOLVER` [98] | \|[69]\| of the last period when a refund and NOT in the monthly register | AEAT [98]; "si ha consignado alguna cantidad en las casillas 96 ó 97 no cumplimente la 98" — a registered declarant's last refund goes to `DEVOLVER_12` |
| `LIQANUAL_COMPENSATION` [85] — or `COMMON_TERRITORY_COMPENSATION` [93] in territory mode | the part of Σ[78] that consumed prior-year credits | AEAT [85]/[93]: credits "generadas en ejercicios anteriores y aplicadas en el ejercicio (… consignado en la casilla 78 de alguna de las autoliquidaciones)" |
| `LIQANUAL_ENDCOMPENSATION` [662] | credits generated in a non-last period of the year and never applied | AEAT [662]: "cuotas a compensar generadas en el ejercicio en alguno de los períodos … distintos del último cuando no se hubiesen aplicado" |
| `COMMON_TERRITORY` [87] | last 303 [65] (= [107], ETP-5391), default 100 | only when Σ last 303 [89]–[92] > 0; otherwise no territory key is sent |
| `ALAVA` [88] / `GUIPUZCOA` [89] / `VIZCAYA` [90] / `NAVARRA` [91] | last 303 [89] / [90] / [91] / [92] | ETP-5391 last-period territorial boxes, same order |
| `390INVESTMENT_REGULARIZATION` [63] | Σ [43] of the periods | AEAT [63]: the annual regularization of investment goods, which the 303s already declared in [43] (part of their [45]); preloading it keeps the 390 result equal to theirs |
| `390FUEL_ADVANCE_PAYMENT` [112] (exercise 2026 on, `Fiscal390PreloadAggregator.addFuelAdvancePayment`) | Σ [112] of the periods (a 303 without it counts 0) | AEAT [112] of the 390: the fuel advance payments "deducido en el ejercicio", i.e. those the 303s took off their [71]. Block 9 carries each period after its [112], and the 390 takes [112] off [86] / [94], so both sides of PAR016 drop by the same amount. Editable and restorable like every preloaded input; a value the user typed before any preload wins |

[85]/[662] come from one walk in period order: each [78] consumes the prior-year carry first —
the first 303's [110] ("cuotas pendientes de compensación de periodos anteriores") — then the
credits generated earlier in the year. When the first 303 has no [110] the carry is unknown and
every [78] is taken as prior-year (the literal AEAT text); `carryOverKnown: false` +
`PRIOR_CARRY_UNKNOWN`. A refund (`D`/`V`/`X`) outside the last period without the monthly register
cannot be a 390 refund: it is treated as a credit and reported (`REFUND_WITHOUT_MONTHLY_REGISTER`).
Keys whose source is unknown are omitted, not zero: with the last 303 missing there is no
`TOTAL_LASTPERIOD`, `TOTAL_LASTPERIOD_DEVOLVER` nor territory key (`LAST_PERIOD_MISSING`).

`monthlyReturn` (`Y`/`N`) is the on-screen `ISMONTHLYRETURN`; omitted, the stored one is used.

### Cuadre

```
expectedResult = [95] − [96] − [97] − [98] − [662]        (all from the 303s)
cuadre:  annualResult − expectedResult,  annualResult = [86]  (territory mode: [94])
OK when both sides, rounded to cents, are equal — no tolerance: the AEAT publishes none
(ETP-5716 decision), so a single cent off is a difference
```

Why these boxes: over the year Σ303[69] = Σ([66] + [77] + [68] + [108]) − Σ[78], and
Σ303[69] = [95] − [96] − [97] − [98] − (credits generated in non-last periods). Those credits
are either applied later in the year (Σ[78] − [85]) or still pending ([662]). The annual result
is [86] = [84] + [659] − [85] with [84] ≈ Σ([66] + [68] + [108]) and [659] ≈ Σ[77] (deferred import
VAT), so [86] ≈ Σ303[69] + (Σ[78] − [85]) = [95] − [96] − [97] − [98] − [662]. The 303 figures
are the state's share ([66] = [64] × [65] %), so in territory mode the counterpart is [94]
(= [92] + [659] − [93], [92] = [84] × [87] %). The identity does not depend on the [85]/[662]
split, so an unknown carry does not by itself create a difference. The 390 side is the result on
screen (live inputs), so the comparison is done by the frontend; `reconcile(annualResult,
expectedResult)` in `Fiscal390PreloadAggregator` gives the same answer server-side: the
`DIFF_303` incident ("Incidents").

The AEAT checks the same identity INSIDE the 390 (`PAR016`): block 9 as filed ([95] − [96] − [97] −
[98] − [662], from the stored inputs) must equal [86] / [94]. A 390 whose block 9 was never
preloaded (stored empty) or was left out of date is rejected, so that case is the blocking
`BLOCK9_NOT_PRELOADED` / `BLOCK9_MISMATCH` (ETP-5716), evaluated from the stored inputs by
`validate` and by the `generate` / `submit` guards.

### Response

```json
{
  "year": 2026, "periodicity": "quarterly", "monthlyReturn": false,
  "declarations": [ {
    "id": "…", "period": "T1", "month": "03", "status": "submitted", "submitted": true,
    "source": "snapshot | live | error", "superseded": 0, "tipo": "I",
    "result": "120.00", "periodResult": "120.00", "kind": "pay | compensate | refund | zero",
    "compensationApplied": "0.00", "fuelAdvancePayment": "0.00",
    "error": "<only with source=error>"
  } ],
  "missingPeriods": [ "T4" ], "lastPeriod": "T4 | null",
  "inputs": { "INGRESAR_01": "0.00", "…": "…", "INGRESAR_12": "0.00", "LIQANUAL_COMPENSATION": "0.00",
              "LIQANUAL_ENDCOMPENSATION": "0.00", "TOTAL_LASTPERIOD": "0.00", "TOTAL_LASTPERIOD_DEVOLVER": "0.00",
              "390FUEL_ADVANCE_PAYMENT": "0.00" },
  "totals": { "85": "0.00", "95": "…", "96": "…", "97": "…", "98": "…", "662": "…" },
  "territory": false, "carryOverKnown": true,
  "expectedResult": "…",
  "warnings": [ { "code": "MISSING_303 | LAST_PERIOD_MISSING | DRAFT_303 | DRAFT_303_IGNORED | PRIOR_CARRY_UNKNOWN | REFUND_WITHOUT_MONTHLY_REGISTER | COMPUTE_FAILED", "periods": "T4" } ]
}
```

`result` is the 303's own [71] (what its screen shows); `periodResult` is [69] − [112], the figure
used; `fuelAdvancePayment` is the 303's [112]. `390FUEL_ADVANCE_PAYMENT` is present only for an
exercise of 2026 on with at least one usable 303.
`DEVOLVER_xx` keys are present only with `monthlyReturn`. `expectedResult` is `null` when no 303
of the year could be used. Tests: `Fiscal390PreloadAggregatorTest`.

## Incidents

The Modelo 390 rules are computed by the backend — the single source of truth — in
`Fiscal390IncidentRules` (pure: every input is a `Facts` field) from facts loaded by
`Fiscal390IncidentsSupport`: the organization exactly as classic reads it (`AEAT390ReportDao`
NIF / org info / legal representatives, `AEAT390Utility.getEpigraphOrgInfo` activities), the
inputs the file is built from, the boxes payload (`warnings`, `annualResult`), the year's 303s
(`Fiscal390PreloadSupport.aggregateYear`) and two invoice queries. A source that fails to load
leaves its facts unknown and its rules silent (logged); a boxes failure is itself the blocking
incident `COMPUTE_FAILED` — or `INCOMPLETE_FISCAL_YEAR` when the cause is the calendar.

A rule is **blocking** when classic rejects (or crashes on) the same data while generating the
file, or the AEAT rejects it; otherwise it is a **warning**.

| Code | Severity | Source (classic / AEAT) | Action |
|---|---|---|---|
| `NO_MAIN_IAE` | block | `AEAT390_NoOrgMainActivity`; TXT page 1 `getEpigraphOrgInfo(org, true).get(0)` | organization `iae` |
| `IAE_WITHOUT_CODE` `{activity}` | block | `AEAT390_Activity_Code_Mandatory` (main + every other activity) | organization `iae` |
| `TOO_MANY_IAE` `{count, max: 5}` | block | the TXT writer keeps the main + 5 others in a 6-slot array: a 6th crashes (Jira listed it as a warning; it is blocking because classic fails) | organization `iae` |
| `UNSUPPORTED_RATE` `{parameter, rate}` | block | calculator warning; classic aborts on that rate | — |
| `INCOMPLETE_FISCAL_YEAR` `{year, missingPeriods: "1,2,…"}` | block | the exercise has no period for those months in the fiscal calendar (classic cannot compute it either) | `fiscalCalendar` |
| `COMPUTE_FAILED` `{message}` | block | the boxes cannot be computed (non-numeric input, no tax report) | — |
| `SUBSTITUTE_ID_INVALID` `{length: 13}` | block | `AEAT390_NoSuplementaryNumber`; AEAT needs 13 digits. Substitute = `ISSUPPLEMENTARY`/`ISRECTIFICATION` = Y or `identification.sustitutiva`; identifier = `SUPPLEMENTARYNO`, else `identification.formerStatement` | — |
| `TERRITORY_PERCENT_MAX` `{box, max: 99}` | block | `AEAT390_99_Percentage_Individual` | box [87]–[91] |
| `TERRITORY_PERCENT_SUM` `{sum}` | block | `AEAT390_100_Percentage_Sum` (only when some % > 0) | box [87] |
| `NO_ORG_NIF` | block | `AEAT390_NoOrgTaxId` | organization `identity` |
| `PERSON_NAME_MISSING` | block | DB check `EM_AEAT390_ISPERSON_MAND_CH` (defensive: the DB already refuses it) | organization `modelo390` |
| `PERSON_REPRESENTATIVE_INCOMPLETE` | block | DB check `EM_AEAT390_REPR_FIS_CH` (defensive) | organization `modelo390` |
| `COMPENSATION_NEGATIVE` `{box}` | block | `AEAT390_AmtPreviousLiqAnualYearNegative` / `AmtPreviousYearNegative` | box [85] / [93] |
| `COMPENSATION_WITH_TERRITORY` | block | `AEAT390_BothTerritoryAndLiqAnual` | box [85] |
| `COMPENSATION_BOTH` | block | `AEAT390_BothAmtPrevious` | box [93] |
| `REFUND_WITHOUT_MONTHLY_REGISTER` | block | `AEAT390_MonthlyReturn_Check` | box [96] |
| `LAST_PERIOD_REFUND_CONFLICT` | block | `AEAT390_TotalLastPeriod_Check` | box [97] |
| `NO_LEGAL_REPRESENTATIVE` | block | AEAT `PAR012` ("Las declaraciones de personas jurídicas deben incluir al menos el NIF de un representante"): a legal entity (`AEAT390_ISPERSON` <> Y) none of whose legal representatives the file carries (the first 3 active `OREP_Representative_Info` rows by `LINE`) has a NIF (`TAXID`). Classic generates the file anyway; the AEAT rejects it. A natural person needs none | organization `modelo390` |
| `UNPOSTED_INVOICES` `{count, sales, purchase, documents}` | warn | issued invoices (`CO`/`CL`/`VO`, processed) of the exercise with `posted <> 'Y'`: classic and the boxes only read posted ones. `documents` = the first 5 numbers | invoices `{sales, purchase}` |
| `MISSING_303` `{periods}` | warn | preload `missingPeriods` | box [95] |
| `BLOCK9_NOT_PRELOADED` `{result, box}` | block | AEAT `PAR016`: block 9 of the STORED inputs is empty while the exercise has 303s (their `expectedResult` is known) and [86]/[94] is not zero — the preload was never saved (e.g. the draft was saved before the 303s existed). Calcular preloads and saves them | `settlements` (the year's 303s) |
| `BLOCK9_MISMATCH` `{difference, block9, result, box, fuelAdvancePayment?, fuel303?}` | block | AEAT `PAR016` ("Los resultados de las autoliquidaciones periódicas (Apartado 9 de la declaración) no coinciden con los resultados de la declaración anual (Casillas 86 ó 94)"): block 9 of the STORED inputs, `[95] − [96] − [97] − [98] − [662]`, differs from [86] (territory mode [94]) at cent precision. Classic generates the file anyway; the AEAT rejects it. No tolerance: the AEAT publishes none for PAR016. Evaluated by the guards too (they need no 303s). When the 390 [112] (boxes payload, 2026 design on) or the 303s' Σ[112] (the preload's `fuelAdvancePayment`) is not zero, `fuelAdvancePayment` (the 390's) and `fuel303` (the 303s') carry both and the text adds a hint: check that [112] matches the sum of the 303s' [112] (block 9 carries each 303 after its own [112], so a [112] left out of the 390 breaks PAR016) | `settlements` |
| `DIFF_303` `{difference, expected, result, box}` | warn | `Fiscal390PreloadAggregator.reconcile` of the stored-inputs result ([86], or [94]) with `expectedResult`, any difference at cent precision (no tolerance). Not raised while a block-9 incident holds (same difference, already blocking) | box [86] / [94] |
| `INACTIVE_TAX_WITH_OPERATIONS` `{tax, invoices}` | warn | an inactive `C_Tax` linked to this report by `OBTL_Tax_Parameter` with posted invoices in the exercise: classic `get390TaxesOrderByRate` reads active taxes only, so they are silently left out | — |
| `NAME_TRUNCATED` `{field, limit, label?}` | warn | `AEAT390String` cuts: razón social 37, first name / each surname 15, natural-person representative 37 (only with a NIF), legal representative 36 (first 3 by line, `label` = NIF). Measured on what the file keeps (upper case, accents folded, `[^A-Z0-9. ]` dropped) | organization `identity` / `modelo390` |
| `BOX98_WITH_96_97` | warn | AEAT instructions: [98] empty when [96] or [97] has an amount | box [98] |
| `NO_BOX` `{parameter, rate, taxes?}` | block with a `rate`, warn without one | calculator warning: a figure the form has no box for (kept in the totals). With a `rate` classic aborts, as with `UNSUPPORTED_RATE`; `taxes` = the names of the taxes. Without one classic still generates the file. Before the 2014 design the `rate` is dropped, so it only warns, but a rate the classic beans have no setter for (such as 0 %) still aborts with a `500` | — |

The SII-active warning stays on the catalog activation (not repeated as an incident).

### `POST /fiscal390/validate?year=&period=0A&id=`

Recomputes every rule of a **draft** from its STORED `manualData` (save first), replaces its rule
incidents (`FiscalDeclCrudHandler.replaceRuleIncidentsNoCommit`: every row whose code is NOT
`AEAT-…`; the last AEAT answer is kept) and commits. Answers every incident of the declaration in
the `GET /incidents` shape plus `frozen`:

```json
{ "frozen": false,
  "data": [ { "code": "TERRITORY_PERCENT_SUM", "severity": "block", "message": "The territory percentages add up to 90 %, not 100 %",
              "params": { "sum": "90" }, "action": { "type": "box", "box": 87 } },
            { "code": "AEAT-E390001", "severity": "warn", "message": "NIF no identificado" } ] }
```

A **submitted** declaration's incidents are frozen: nothing is recomputed or written, `frozen:
true`. `400` without `id`; `404` for a declaration that is not a 390 of the year of the session
org. The page calls it on opening a draft and after every successful save.

**Stored shape.** A rule incident is one `ETGO_FISCAL_DECL_INCIDENT` row: `CODE` = rule code,
`SEVERITY`, and `MESSAGE` = `{"text": <English fallback>, "params": {...}, "action": {...}}`
(`FiscalDeclCrudHandler.structuredMessage`) — no new column. The shared read path
(`GET /fiscal<model>/incidents`, `incidentsJson` / `putMessageFields`) unfolds such a message into
`message` + `params` + `action`; any other message (an AEAT answer, a 303 row) is returned as-is.
`action.type` is `box` (`box`), `sources` (`box`, the Facturas tab filtered by it — no rule uses it
today: the lines behind the affected incidents are, by definition, not in that tab),
`organization` (`section`: `identity` | `iae` | `modelo390`) or `invoices` (`sales`, `purchase`).

### Guards

`generate` and `submit` (production) evaluate the **blocking** rules fresh — never from the stored
rows, which can be older than the last change to the organization — for the inputs the file is
built from: `generate` the stored inputs of the latest declaration overridden by the request,
`submit` the stored inputs (`Fiscal390IncidentsSupport.blockingIncidents`; the year's 303s are
loaded too, so an empty block 9 is `BLOCK9_NOT_PRELOADED` there as in `validate`; the invoice
queries of the warnings are not). While one holds, `generate` answers `409` with
`error.code = BLOCKING_INCIDENTS` and `error.incidents`, and `submit` the failure JSON with
`errorCode = BLOCKING_INCIDENTS` and `incidents`. Nothing is written by a guard. Test mode
(`testMode: true`, ServValiDos) is not guarded, as before. **Manual registration is deliberately
ungated: the declaration was filed outside Etendo** — the status change to `submitted` /
`submitted_ack` (`PUT /declarations`, manual method) evaluates no rule, and the page does not
gate those two paths either (as for the 303). Tests: `Fiscal390IncidentRulesTest`
(every rule, positive and negative), `Fiscal390IncidentsSupportTest`,
`FiscalDeclCrudHandlerTest` (replace keeps `AEAT-…`, structured message),
`Fiscal390BoxesHandlerTest` (generate guard), `Fiscal390SubmissionSupportTest`.

## One ordinary per exercise

A per-model hook, not a model literal in the shared CRUD handler: `Fiscal390BoxesHandler`
overrides `AbstractFiscalHandler.allowsSingleOrdinary()` (default `false`), and
`linkSubmittedSnapshotProviders` wires that rule, through the same per-model handler map, into
every `FiscalDeclCrudHandler` (`setSingleOrdinaryModel`). `POST /declarations` of an ordinary
390 when one already exists for the org/year (any status) answers

```json
{ "error": { "status": 409, "code": "DUPLICATE_ORDINARY", "message": "…", "existingId": "<id>" } }
```

`existingId` is the latest ordinary (highest `DECL_SEQ`). A substitute declaration
(`type: "com"`) is still allowed. 303/349 are unchanged (rectificativa flow, ETP-5187).

## Manual test against a stub (ETP-5716)

Repeatable checks of the AEAT validation for QA. **Never against the real AEAT and never a real
presentation:** a client with a fiscal certificate and `ETSG_ForceTestMode` off would file for
real. Use a client without the SIF fiscal setup, or keep the presentation steps on the stub.

1. **Stub.** Any local HTTP server on `POST /ServValiDos` that answers one fixed JSON body per run:

   | Scenario | Body |
   |---|---|
   | accepted | `{"respuesta":{"pdf":["JVBERi0xLjQK"]}}` |
   | accepted with warnings | `{"respuesta":{"avisos":["W123 - aviso de prueba"],"pdf":["JVBERi0xLjQK"]}}` |
   | rejected | `{"respuesta":{"errores":["PAR016 - error de prueba","Error sin código"]}}` |
   | not validated | `{"respuesta":{}}` (neither a PDF nor an error), or an HTML page |
   | connection failure | stop the stub (refused), or let it sleep more than 30 s (read timeout) |

2. **Point the validator at it.** Insert the `AEAT303_ValidationEndpoint` preference by SQL (it
   cannot be created from the Preference window: it is read as a property-list preference but
   not registered in the property list — SQL in "AEAT protocol summary" of
   `modules/org.openbravo.module.aeat303.es/doc/aeat-303-electronic-submission.md`). Delete the
   row when done.
3. **390 download.** On a draft 390 with no blocking rule, "Generar fichero 390", once per
   scenario. Expect: the file downloads every time; accepted → success toast and
   `VALIDACION-390-<year>-0A.pdf` in the Justificante tab (a second accepted run replaces it,
   never two); warnings → amber result step, warning rows in Incidencias; rejected → red result
   step, `AEAT-PAR016` and the uncoded error as blocking rows, Incidencias banner red with
   "Revísalas antes de presentar la declaración.", Generar/Presentar still enabled; not validated
   / connection failure / AEAT validator outage (`EV0 … no disponible`) → amber "No se ha podido
   validar…", incidents unchanged, attempt row `not_validated` (`connection_failure` for the
   connection failure); a connection failure by timeout returns in about 30 s.
4. **Attempt log.** After each run:
   `SELECT outcome, environment, aeat_host, error_codes, warning_codes FROM etgo_fiscal_aeat_attempt ORDER BY created DESC LIMIT 1;`
   — path `download`, environment `override` (host `localhost`), rejected codes `PAR016,UNCODED`.
5. **Validation before a presentation.** Only with "Validar sin presentar" checked is nothing
   filed — a real presentation (unchecked) with the stub answering `rejected` stops at the
   validation (`stage: "validation"`, "Declaración no presentada…", draft unchanged, one
   `pre_submission_validation` row and no `direct_submission` row). Run the "accepted" or
   "no answer" variants of this step only when the presentation endpoint is also a stub
   (`AEAT303_ProdEndpoint`) or `ETSG_ForceTestMode` is on, since they proceed to present.

## Module dependencies

GO imports classic 390 classes. The jars come from the `localization.spain.extensions` bundle
(as for 303/349), and `AD_MODULE_DEPENDENCY` now declares `org.openbravo.module.aeat390.es`
(5.0.0, MAJOR) and `org.openbravo.module.organization.representative.es` (3.1.0, MAJOR; imported
by `AEAT390ReportDao`). `org.openbravo.module.epigrafes.iae.es` is reached transitively through
aeat390. Run `update.database` before any `export.database`, or the export drops these rows.

## Extension points for the next steps

- Submission: done (`POST /fiscal390/submit`, above).
- 303 preload: done (`GET /fiscal390/preload`, above).
- Incidents: done (`POST /fiscal390/validate` and the guards, above). A new rule is a method in
  `Fiscal390IncidentRules`, its facts in `Fiscal390IncidentsSupport.loadFacts`, and its text
  `fm.m390.incident.<CODE>` in the frontend locales.
- Invoice sources tab: done as its own endpoint (`GET /fiscal390/sources`, above), so the boxes
  payload and its snapshot stay fixed-size.
