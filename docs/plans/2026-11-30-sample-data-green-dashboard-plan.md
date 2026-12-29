# Sample data: green dashboard, dates relative to signup, draft documents — plan

Status: implemented (2026-11-30, ETP-6495), verified on a local signup; tests written, not yet
run. Extends ETP-5426 (opt-in signup sample data). The procedure to change the dataset again is in
`docs/onboarding-flow.md` ("Changing the sample data").

**As built (differs from the draft below):** the small comparison sales are invoice + collection
only (no order/shipment, so no back-dated stock movements) at anchor − 28/30/31/120/365/370 days;
the anchor-day sale ships from the main warehouse's bin; `EARLIEST_DATE` is 2025-04-11; only April
and December 2025 are open in GOClient. On a real signup on 2026-11-30 every range was green
(e.g. 12 months: revenue 227,008 vs purchases 191,669, previous period 1,840; Caja +40,046.29).
Five signup days in five years (first of a month after a short one, early January after a leap
year) show no trend badge on mtd/ytd — neutral, never red.

## Problem

A demo tenant born with the sample data sees a red dashboard, and soon an empty one:

| Metric (GOClient sample rows) | Value |
|---|---|
| Sales invoices, net | 8,428 € |
| Purchase invoices, net | 191,669 € (invoice 10000003 alone: 207,636 € gross) |
| Net result | ≈ −183,000 € → red X in `FinancialSummaryCard` |
| "Caja" `CURRENTBALANCE` | −226,661.91 € |
| Document dates | 2026-01-01 … 2026-04-16, imported verbatim |

The widgets measure windows ending at `NOW()` (`WidgetQueryHelper`: mtd, last30d, last90d, ytd,
lastYear — the dashboard default). Fixed dates leave every window empty once they age out, and
an empty previous window hides the trend badge (`hasPrevious === false`).

## Goal

For a tenant signing up on any day, the sample data shows, in every dashboard range:

1. **Financial summary**: net result > 0.
2. **Trend**: current period revenue > previous period revenue, previous period non-empty.
3. **Treasury**: "Caja" balance > 0; pending collections > pending payments.

Plus draft documents to work with: sales order, purchase order, sales invoice, purchase
invoice, goods shipment, goods receipt.

## Decisions

- **Add, do not modify.** No existing document row changes. Derived aggregate rows that selling
  the existing stock necessarily changes (`M_STORAGE_DETAIL`, `FIN_FINANCIAL_ACCOUNT`
  balance, business partner open balance) are accepted (user decision, 2026-11-30).
- **No row is ever deleted** from the GOClient XMLs: `install.source` reads the same files
  (ETP-5079).
- **Add calendar year 2025 to GOClient** so the "13 months ago" sale can be authored (user
  decision, 2026-11-30).
- **Data is authored, not hand-written**: real documents created in GOClient on a throwaway
  local environment (NEO API), then exported; the diff must contain only additions plus the
  derived aggregates above.

## Design

### 1. Date shift at import (code)

- Anchor `2026-04-16` (latest business date of the dataset), a constant in
  `OnboardingSampleDataDefinition`.
- Every date/timestamp value of a sample-data table is shifted by `signupDate − anchor` whole
  days in the sample-data pass of `OnboardingDatasetNormalizer` (beside the `POSTED` rewrite),
  including `CREATED`/`UPDATED`. Format and time-of-day are preserved.
- Sentinels (`9999-12-31`, e.g. `M_COSTING.DATETO`) are never shifted.
- Pooled tenants: the shift uses the date the sample data is imported (claim time).
- **Calendar coverage**: the demo tenant calendar holds only the dataset year (2026). The
  sample-data service must make sure every calendar year spanned by the shifted dates exists
  (reuse `FiscalCalendarSupport`) so documents can be posted and drafts completed. To verify on
  the local environment first.

### 2. New completed sales (data)

Constraints derived from the windows (A = anchor = signup day after the shift):

| Need | Sale to add |
|---|---|
| mtd on day 1 sees only day A, which holds ≈ 175 k€ net of purchases | ≈ 190 k€ net on A (Queso Sardo, Fernet, Agua from the 2026-04-16 purchase), collected into Caja |
| mtd / last30d previous window non-empty, smaller | small sale ≈ A − 40 days |
| last90d previous window | small sale ≈ A − 120 days |
| ytd / lastYear previous window | small sale ≈ A − 375 days (2025, needs the new calendar year) |
| Pending collections > pending payments | leave one or two new sales unpaid |

Exact quantities are fixed after checking remaining stock in the environment.

### 3. Draft documents (data)

One draft each — sales/purchase order, sales/purchase invoice, shipment/receipt — dated A or
the days just before. Drafts do not affect the KPIs (`docstatus IN ('CO','CL')`), payments or
stock. Document numbers are realigned by the existing `ALIGN_DOCTYPE_SEQUENCES_SQL`.

### 4. Tests (written, run by the user)

- Normalizer/definition unit tests: shift applied, sentinel kept, `POSTED` rewrite still
  applied, `CREATED`/`UPDATED` shifted.
- Dataset guard test: reads the GOClient XMLs, shifts them to several signup dates (1st of a
  month, mid-month, 1st of January) and asserts, for every range, net > 0 and current > previous
  (> 0). Prevents a future dataset edit from turning the dashboard red silently.

### 5. Validation

Local signup with sample data → dashboard green in its three parts for every range; drafts
visible and completable; documents post.

## Steps

1. Throwaway environment with GOClient; add year 2025; open the needed periods.
2. Create the sales (NEO API), the drafts; export; verify the diff (additions + aggregates only).
3. Implement the date shift + calendar coverage; write the tests.
4. Docs: `onboarding-flow.md` (sample data section).
5. Validate end to end.
