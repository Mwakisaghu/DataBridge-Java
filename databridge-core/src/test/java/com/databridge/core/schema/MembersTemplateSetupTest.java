package com.databridge.core.schema;

import com.databridge.core.domain.TemplateKind;
import com.databridge.core.finding.Finding;
import com.databridge.core.finding.ValueMasker;
import com.databridge.core.service.Samples;
import com.databridge.core.setup.FindingValueMode;
import com.databridge.core.setup.SetupLoader;
import com.databridge.core.validation.SheetData;
import com.databridge.core.validation.Validator;
import com.databridge.core.validation.WorkbookReader;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shipped Template Setup for Members corrects the template to what BC table 52185700 and its enums
 * accept: option captions (a configuration package imports options by caption), field lengths and NotBlank.
 */
class MembersTemplateSetupTest {

    @TempDir Path tmp;

    private static final Path STATIC = Samples.dir().resolve("clean").resolve("Sample Static Data Templates.xlsx");

    private TableSchema members(Path file) throws Exception {
        WorkbookSchema w = new SchemaExtractor(SetupLoader.loadDefaults().templates(), 10).extract(file);
        return w.sheets().stream().filter(t -> t.sheetName().equals("Members")).findFirst().orElseThrow();
    }

    private static Map<String, FieldDef> byCaption(TableSchema t) {
        return t.fields().stream().collect(Collectors.toMap(FieldDef::caption, Function.identity()));
    }

    private static List<String> captions(FieldDef f) {
        return f.options().stream().map(OptionValue::caption).toList();
    }

    @Test
    void optionListsFollowTheBcEnums() throws Exception {
        TableSchema t = members(STATIC);
        Map<String, FieldDef> f = byCaption(t);
        assertEquals(52185700, t.tableId());
        assertEquals(List.of("", "Open", "New", "Active", "Dormant", "Deceased", "Closed", "Withdrawn"), captions(f.get("Status")));
        List<String> sub = captions(f.get("Sub Status"));
        assertEquals(18, sub.size());
        assertEquals("Withdrawn", sub.get(8), "enum value 8 is Withdrawal with Caption 'Withdrawn'");
        assertEquals(List.of("Pending Verification", "Rejected", "Retiree", "Pending Insurance Claim"), sub.subList(14, 18));
        assertEquals(List.of("Single Member Account", "MFI Account"), captions(f.get("Account Type")));
        assertEquals("Group Account No.", captions(f.get("Primary Identification Type")).get(7));
        assertEquals(captions(f.get("Primary Identification Type")), captions(f.get("Secondary Identification Type")));
        assertEquals("None", captions(f.get("Recruited by Type")).get(0));
        assertEquals("Sales Representative", captions(f.get("Recruited by Type")).get(8));
        for (String c : List.of("Status", "Sub Status", "Account Type", "Recruited by Type")) {
            assertEquals(FieldSource.TEMPLATE_SETUP, f.get(c).source(), c);
        }
        // Columns the setup does not name keep the template's own comment.
        assertEquals(FieldSource.TEMPLATE_COMMENT, f.get("Gender").source());
        assertEquals(List.of("", "Male", "Female", "Others"), captions(f.get("Gender")));
        assertTrue(t.warnings().isEmpty(), t.warnings().toString());
    }

    @Test
    void lengthsAndRequiredFollowTheBcTable() throws Exception {
        Map<String, FieldDef> f = byCaption(members(STATIC));
        assertEquals(20, f.get("Secondary Identification").length(), "BC field 71 is Code[20]; the template says Code10");
        assertTrue(f.get("Primary Identification").required(), "BC field 70 is NotBlank");
    }

    @Test
    void valuesBcAcceptsPassAndTemplateOnlyValuesAreFlagged() throws Exception {
        // Copy the clean sample and put BC-only values (now accepted) and template-only values (now flagged)
        // into its Members sheet. Row numbers are Excel rows; data starts on row 4.
        Path file = tmp.resolve("members.xlsx");
        try (InputStream in = Files.newInputStream(STATIC); Workbook wb = new XSSFWorkbook(in)) {
            Sheet s = wb.getSheet("Members");
            Map<String, Integer> col = new java.util.HashMap<>();
            for (var c : s.getRow(2)) col.put(c.getStringCellValue(), c.getColumnIndex());
            put(s, 4, col.get("Status"), "Withdrawn");
            put(s, 5, col.get("Sub Status"), "Retiree");
            put(s, 6, col.get("Account Type"), "MFI Account");
            put(s, 7, col.get("Recruited by Type"), "Sales Representative");
            put(s, 8, col.get("Secondary Identification"), "AB12345678901");       // 13 characters: too long for Code10
            put(s, 9, col.get("Sub Status"), "Withdrawal");                       // the template's caption, not BC's
            put(s, 10, col.get("Account Type"), "Business Loan Account");          // not in the BC table
            put(s, 11, col.get("Primary Identification"), null);                  // NotBlank in BC
            try (OutputStream out = Files.newOutputStream(file)) { wb.write(out); }
        }
        WorkbookSchema schema = new SchemaExtractor(SetupLoader.loadDefaults().templates(), 10).extract(file);
        List<SheetData> sheets = WorkbookReader.read(file, schema, TemplateKind.STATIC).stream()
                .filter(d -> d.schema().sheetName().equals("Members")).toList();
        List<Finding> found = new Validator(List.of(), new ValueMasker(FindingValueMode.MASKED)).validate(sheets).findings();
        List<String> keys = found.stream().map(x -> x.row() + "|" + x.field() + "|" + x.ruleType() + "|" + x.severity() + "|" + (x.autoFixable() ? "fix" : "-")).sorted().toList();
        assertEquals(List.of(
                "10|Account Type|OPTION|CRITICAL|-",
                "11|Primary Identification|REQUIRED|CRITICAL|-",
                // The template's caption is two edits from BC's only match, so cleaning (OPTION_MATCH) fixes it.
                "9|Sub Status|OPTION|WARNING|fix"), keys);
    }

    private static void put(Sheet s, int excelRow, int col, String v) {
        Row r = s.getRow(excelRow - 1);
        if (v == null) { if (r.getCell(col) != null) r.removeCell(r.getCell(col)); return; }
        var cell = r.getCell(col) == null ? r.createCell(col) : r.getCell(col);
        cell.setBlank(); // the samples hold inline strings; without a reset POI keeps the old text beside the new
        cell.setCellValue(v);
    }
}
