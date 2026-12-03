package com.databridge.core.setup;

import com.databridge.core.domain.TemplateKind;
import com.databridge.core.service.Samples;
import com.databridge.core.validation.RuleDef;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The template catalogue: the shipped workbooks' sheets, Template Setup details and the rules on each sheet. */
class TemplateCatalogueTest {

    private final TemplateCatalogue shipped = TemplateCatalogue.shipped();
    private final EffectiveSetup defaults = SetupLoader.loadDefaults();
    private final List<RuleDef> rules = com.databridge.core.validation.RuleLoader.defaults();

    private static TemplateCatalogue.Entry entry(List<TemplateCatalogue.Group> groups, TemplateKind kind, String sheet) {
        return groups.stream().filter(g -> g.kind() == kind).flatMap(g -> g.templates().stream())
                .filter(e -> e.sheetName().equals(sheet)).findFirst().orElseThrow(() -> new AssertionError(kind + " " + sheet));
    }

    @Test
    void shippedCatalogueHasTheThreeOfficialWorkbooksInOrder() {
        List<TemplateCatalogue.Workbook> w = shipped.workbooks();
        assertEquals(List.of(TemplateKind.STATIC, TemplateKind.HR, TemplateKind.TRANSACTIONAL), w.stream().map(TemplateCatalogue.Workbook::kind).toList());
        assertEquals(List.of(24, 6, 10), w.stream().map(x -> x.sheets().size()).toList());
        assertEquals("Chart of Account", w.get(0).sheets().get(0).sheetName());
        assertEquals("ITEM LIST", w.get(2).sheets().get(9).sheetName());
        TemplateCatalogue.Sheet members = shipped.sheet(TemplateKind.STATIC, "members").orElseThrow();
        assertEquals(60, members.captions().size());
        assertEquals(List.of("No.", "Salutation", "Name"), members.captions().subList(0, 3));
        assertEquals("Staff No.", members.captions().get(26), "the official template's caption for BC field 40");
        for (TemplateCatalogue.Workbook x : w) for (TemplateCatalogue.Sheet sh : x.sheets()) {
            assertFalse(sh.captions().isEmpty(), sh.sheetName() + " has captions");
        }
    }

    @Test
    void sampleWorkbooksMatchTheCatalogue() throws Exception {
        Map<TemplateKind, String> files = Map.of(TemplateKind.STATIC, "Sample Static Data Templates.xlsx",
                TemplateKind.HR, "Sample HR Data Templates.xlsx", TemplateKind.TRANSACTIONAL, "Sample Transactional Data Templates.xlsx");
        for (TemplateCatalogue.Workbook w : shipped.workbooks()) {
            List<String> sample = new ArrayList<>();
            try (InputStream in = Files.newInputStream(Samples.dir().resolve("clean").resolve(files.get(w.kind())));
                 Workbook wb = WorkbookFactory.create(in)) {
                for (int i = 0; i < wb.getNumberOfSheets(); i++) sample.add(wb.getSheetName(i));
            }
            List<String> catalogue = w.sheets().stream().map(TemplateCatalogue.Sheet::sheetName).toList();
            assertEquals(List.of(), catalogue.stream().filter(s -> !sample.contains(s)).toList(), w.kind() + ": catalogue sheets missing from the sample");
            // The sample Static workbook has one sheet the official template does not; it is deliberately not catalogued.
            List<String> extra = sample.stream().filter(s -> !catalogue.contains(s)).toList();
            assertEquals(w.kind() == TemplateKind.STATIC ? List.of("File Movement Files") : List.of(), extra, w.kind() + ": sample-only sheets");
        }
    }

    @Test
    void membersCarriesItsPackageHeaderRulesAndTheTemplatesItNeeds() {
        List<TemplateCatalogue.Group> g = shipped.groups(defaults.templates(), rules);
        assertEquals(List.of(TemplateKind.STATIC, TemplateKind.HR, TemplateKind.TRANSACTIONAL), g.stream().map(TemplateCatalogue.Group::kind).toList());
        assertEquals("Static Data Templates", g.get(0).title());
        TemplateCatalogue.Entry m = entry(g, TemplateKind.STATIC, "Members");
        assertEquals("Members", m.tableName());
        assertEquals(52185700, m.tableId());
        assertEquals(8, m.rules());
        assertEquals(List.of("Customer Employer_Tenant"), m.needs());
        assertTrue(m.templateSetup(), "step 1 ships a Members Template Setup");

        TemplateCatalogue.Entry guarantors = entry(g, TemplateKind.STATIC, "Loan Guarantors and Security");
        assertEquals(List.of("Loans", "Members"), guarantors.needs());
        assertEquals(List.of(), entry(g, TemplateKind.STATIC, "Customer Employer_Tenant").needs());
        assertEquals(List.of("Members"), entry(g, TemplateKind.HR, "Employee Upload").needs());
    }

    @Test
    void sheetsWithoutAPackageHeaderTakeTheTableFromTemplateSetup() {
        List<TemplateCatalogue.Group> g = shipped.groups(defaults.templates(), rules);
        TemplateCatalogue.Entry coa = entry(g, TemplateKind.STATIC, "Chart of Account");
        assertEquals("G/L Account", coa.tableName());
        assertEquals(15, coa.tableId());
        TemplateCatalogue.Entry tb = entry(g, TemplateKind.TRANSACTIONAL, "TRIAL BALANCE");
        assertEquals(null, tb.tableId());
        assertTrue(tb.templateSetup(), "the shipped setup types its columns but names no BC table");
        assertFalse(entry(g, TemplateKind.HR, "Leave types").templateSetup());
    }

    @Test
    void aTemplateSetupSheetOutsideTheCatalogueIsListedUnderOther() {
        TemplateSetup setup = new TemplateSetup();
        SheetSetup extra = new SheetSetup();
        extra.setSheetName("File Movement Files");
        extra.setTableName("File Movement");
        extra.setTableId(52186500);
        setup.put(extra);
        List<TemplateCatalogue.Group> g = shipped.groups(setup, rules);
        TemplateCatalogue.Group other = g.get(g.size() - 1);
        assertEquals(TemplateKind.OTHER, other.kind());
        assertEquals(List.of("File Movement Files"), other.templates().stream().map(TemplateCatalogue.Entry::sheetName).toList());
        assertEquals(52186500, other.templates().get(0).tableId());
        assertEquals(3, shipped.groups(new TemplateSetup(), rules).size(), "no Other group without such sheets");
    }

    @Test
    void disabledRulesAreNotCountedAndLookupIgnoresCase() {
        List<RuleDef> some = rules.stream().filter(r -> "Members".equals(r.getSheet())).collect(Collectors.toList());
        RuleDef employer = some.stream().filter(r -> r.getId().equals("members.employer")).findFirst().orElseThrow();
        employer.setEnabled(false);
        TemplateCatalogue.Entry m = shipped.find(TemplateKind.STATIC, "  members ", defaults.templates(), some).orElseThrow();
        assertEquals(7, m.rules());
        assertEquals(List.of(), m.needs(), "a disabled reference needs nothing");
        assertTrue(shipped.find(TemplateKind.HR, "Members", defaults.templates(), some).isEmpty(), "Members is not an HR template");
    }

    @Test
    void aBrokenCatalogueIsRefused() {
        assertThrows(SetupException.class, () -> TemplateCatalogue.of(List.of(new TemplateCatalogue.Workbook(null, "x", List.of()))));
        assertThrows(SetupException.class, () -> TemplateCatalogue.of(List.of(
                new TemplateCatalogue.Workbook(TemplateKind.STATIC, "x", List.of(new TemplateCatalogue.Sheet(" ", null, null, null))))));
    }
}
