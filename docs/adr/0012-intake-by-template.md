# ADR 0012: Intake and findings by template

Status: accepted, December 2026 (built in steps; see "Build steps")

## Context

Intake validates whole workbooks by kind (Static, HR, Transactional): every sheet of every workbook in a
submission is validated together, findings can be filtered by sheet, values are masked, and the exception
register is a separate download from the check page. Consultants want to work one template at a time
(for example Static > Members) and to see the actual values in findings and in the register.

## Decisions

- **Pick a template, then a file.** The list comes from a shipped catalogue of the three official
  template workbooks (`setup/templates/catalogue.json`, 40 sheets) plus any Template Setup sheet that is
  not in it (listed under Other). `GET /api/templates` returns it grouped by workbook, with each
  template's BC table, enabled rule count and the templates its rules need.
- **Lone sheet rule:** accepted when at least 90% of the template's column captions (from the catalogue) are
  found; the check's note gives the count. Template Setup for the template is applied to it.
- **The file** can be the full template workbook (only the chosen sheet is validated) or a workbook with
  just that sheet. A lone sheet with another name (e.g. "Sheet1") is accepted when its captions match the
  template, and the check says so. If the sheet is not in the file, nothing runs and the reason is given.
- **Only that template's rules** run: template checks, its Rule Setup rules and, for TRIAL BALANCE, its
  reconciliation. Rules of other templates that point into it (e.g. Nominees' "member must exist") run
  when those templates are validated.
- **Cross-template references:** customers and employers become a setup per client (loaded from the
  Customer Employer_Tenant sheet or created by hand), and the employer reference checks against it.
  Other references are checked when the referenced template is part of the same validation (including
  when it is in the uploaded workbook), and otherwise listed as "not checked, needs <template>".
- **Whole-workbook submission stays** for runs where everything is uploaded together.
- **Run-level summary:** sign-off, readiness and the package gate use, per template, the latest check
  that covered it. A template never validated is listed as such, never counted as passing.
- **Values in findings:** the installation sets "Client values shown in findings" to FULL; the shipped
  default stays MASKED. All signed-in users see the values. This changes ADR 0001: real values are kept
  in the database until cleared. They are cleared, audited and without values in the audit, when the run
  is closed, when an admin clears them, or when the whole project is deleted (a new, audited ADMIN
  action). Database backups are out of scope for now (none are taken).
- **Record key:** findings and the register carry the record key (Member No. for Members). Member numbers
  are formatted to at least 6 characters with leading zeros (493 → 000493); the width is a setting.
- **Report:** the exception register is extended (per template or all, real values, record key,
  per-column quality) and replaces the one-time validation report planned in ADR 0011 step 8. The
  cleaning report stays a one-time download.
- This work comes before ADR 0011 step 2 (client-scoped setups).

## Build steps

1. Template catalogue and `GET /api/templates`. (done)
2. Single-template submission: scope, missing-sheet and lone-sheet handling, scoped rules, cross-template
   lookups, V8 scope columns. (done; until step 3, sign-off, readiness and the package gate read whole-workbook
   checks only, and waivers carry over from the latest check that covered each sheet)
3. Run-level summary for sign-off, readiness and the package gate.
4. Check page: template picker, per-template summary, column quality.
5. Full values, record key and member-number width; clearing on run close, by admin, and project deletion.
6. Register per template with real values, record key and column quality; download audit.
7. Customers and employers setup and the employer reference against it.
8. Intake UI.
