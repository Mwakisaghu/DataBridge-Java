-- =============================================================================
-- Intake by template (ADR 0012): a check may validate one template (a sheet of
-- a template workbook) instead of whole workbooks. Both columns NULL = whole
-- workbooks, as before. scope_note says how the template was found when that
-- needs saying (a lone sheet accepted under another name). No client data.
-- =============================================================================

ALTER TABLE validation_check ADD scope_kind VARCHAR(20) NULL;
ALTER TABLE validation_check ADD scope_sheet NVARCHAR(250) NULL;
ALTER TABLE validation_check ADD scope_note NVARCHAR(500) NULL;
