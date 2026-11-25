# ADR 0011: Members workflow (validate, report, clean, transform, report)

Status: accepted, November 2026 (built in steps; see "Build steps")

## Context

Consultants clean SACCO member data in Excel before each mock run: names, ID numbers, KRA PINs,
phones, e-mails, dates, gender, statuses and substatus, salutation, member class and Terms of
Employment. DataBridge should do this work through setups, not code per client, for the Members sheet
of the Static template (BC table 52185700), and give the consultant reports with the real values to
share with the client, without DataBridge keeping client data (ADR 0001).

Sources of truth: the Members sheet of the Static Data Templates (row-1 package header, captions,
header comments) and the BC table 52185700 with its enums. Where they differ, the template is
corrected in Template Setup, not worked around in rules.

## Decisions

- **Flow**: upload (as today) → validation → validation report → cleaning and transformation →
  cleaning report → cleaned workbook in the template layout, ready to submit again.
- **Reports carry real values and are never stored.** The validation report is built in the same
  request as validation, from the rows already in memory, before the submission's workspace is
  destroyed; the cleaning report is built in the same request as cleaning and returned with the cleaned
  workbook in one ZIP. Stored findings stay masked and the stored change log keeps no values, exactly
  as before. Each report download is audited (who, when, run, check or job) without values. Any
  signed-in user may download them for now; access is one constant so it can be narrowed to roles.
- **Report value setting** reuses `FindingValueMode` and `ValueMasker` (default FULL for reports only).
  The "Client values shown in findings" setting is unchanged; its FULL mode stores values and is not
  used for these reports.
- **BC validates names and phones on import** (the configuration package validates fields), so:
  - First Name, Last Name (BC "Middle Name") and Other Names are cleaned of special characters and
    hyphens and stay in capitals, as BC stores them. BC also forbids spaces in First and Last Name.
  - Name (field 3, no character checks in BC) is cleaned to Proper Case; apostrophes do not start a
    new capital (NG'ANG'A → Ng'ang'a), hyphens and spaces do.
  - Doubled apostrophes collapse to one; stray symbols at the start or end of each name part are
    removed; spaces are trimmed and collapsed. A semicolon, colon or backtick between letters is only
    flagged; an optional cleaning rule, off by default, turns it into an apostrophe.
  - Phone No. and Transactional Mobile Number are formatted as 254XXXXXXXXX (no +). The format is a
    setting, not code; the shipped default stays +254 so existing installations and tests do not change.
- **Dates**: blank, unreadable, after the run's cutoff date (not "today") and before 1900 are flagged;
  cleaning writes dates as real dates displayed dd/mm/yyyy.
- **A one-word name** goes to First Name when names are split.
- **Mappings** ("change this to this") are a setup the consultant maintains: status codes, Status to
  Sub Status, salutations, member classes, Terms of Employment, gender. A value with no mapping is
  never changed (never "Unknown" or "Not Found"); it is listed in the cleaning report and validation
  reports it.
- **Client-specific setups** (mappings, phone format, client rules) belong to the client and apply to
  all its projects. Setup changes do not need a second approver (no maker-checker on setups).

## Template Setup corrections for Members (step 1)

Shipped in `setup/templates/static-templates.json`, because they are facts about the BC table, not
client choices:

| Column | Template | BC | Setup |
|---|---|---|---|
| Status | options 0–6 | enum Member Status 0–7 (adds Withdrawn) | BC list |
| Sub Status | options 0–13, value 8 "Withdrawal" | enum Member Status Sub Flags 0–17, value 8 caption "Withdrawn" | BC captions |
| Account Type | Single Member Account, Business Loan Account, Chama Investment | Option, captions Single Member Account, MFI Account | BC captions |
| Primary / Secondary Identification Type | options 0–6 | enum Identification Type 0–7 (adds Group Account No.) | BC list |
| Recruited by Type | option 0 blank, 0–7 | enum Recruited By 0 None … 8 Sales Representative | BC list |
| Primary Identification | Code20 | Code[20], NotBlank | required |
| Secondary Identification | Code10 | Code[20] | Code20 |

A configuration package imports option values by caption, so the setup lists captions. Gender,
Marital Status, Terms of Employment, Member Category (Account Category) and Type of Application
already match the BC enums.

Still open: BC rebuilds Name as First + ' ' + Other + ' ' + Last (in capitals) whenever First, Last
or Other Names is validated, so a Proper Case Name survives only if the package validates Name after
the name parts or does not validate the parts' effect on Name; to be confirmed in a BC sandbox import.
Whether Service No. is Payroll/Staff No. and Service Number is TSC Number; where Member
Type (for member class) comes from. Columns BC cannot import (Group Account No. is a FlowField; Age,
Recruited By Name and Electrol Zone Descr. are read-only) need a "not imported" flag in Template Setup.

## Build steps

1. Template Setup corrections for Members (this change).
2. Client-scoped setups (rules, cleaning, mappings, settings resolved run → project → client).
3. Phone format setting (254 / +254) for Phone No. and Transactional Mobile Number.
4. Name rule type and name cleaning actions (tidy, optional ;/:/` → ', Proper Case for Name, capitals
   for First/Last/Other).
5. Dates: compare with the run cutoff and 1900; cleaning to real dates shown dd/mm/yyyy.
6. Mapping Setup and the MAP cleaning action; UI page.
7. Derivations: name split and join, Sub Status from Status, member class.
8. Validation report with real values.
9. Cleaning report and ZIP download.
10. UI: Intake and Cleaning buttons, Setup pages.
