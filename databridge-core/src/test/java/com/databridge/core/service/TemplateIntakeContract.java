package com.databridge.core.service;

import com.databridge.core.domain.Client;
import com.databridge.core.domain.FindingFilter;
import com.databridge.core.domain.MigrationRun;
import com.databridge.core.domain.Project;
import com.databridge.core.domain.RunType;
import com.databridge.core.domain.StoredFinding;
import com.databridge.core.domain.TemplateKind;
import com.databridge.core.domain.TemplateScope;
import com.databridge.core.domain.ValidationCheck;
import com.databridge.core.finding.Finding;
import com.databridge.core.finding.FindingStatus;
import com.databridge.core.validation.SheetStat;
import com.databridge.core.validation.SkippedRule;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Intake by template (ADR 0012): one template of a workbook validated on its own. Run against the in-memory store
 * ({@link TemplateIntakeTest}) and the database schema (JdbcTemplateIntakeTest).
 */
public abstract class TemplateIntakeContract {

    @TempDir Path tmp;
    private Fixture fx;
    private MigrationRun run;

    private static final TemplateScope MEMBERS = new TemplateScope(TemplateKind.STATIC, "Members");
    private static final String STATIC = "Sample Static Data Templates.xlsx";

    protected abstract Fixture fixture(Path tmp);

    @BeforeEach
    void setUp() {
        fx = fixture(tmp);
        Client c = fx.migrations.createClient("TPL", "TEMPLATE SACCO", "harry");
        Project p = fx.migrations.createProject(c.id(), "TPL", "Template intake", null, "harry");
        run = fx.migrations.openRun(p.id(), RunType.MOCK, LocalDate.of(2026, 10, 31), "harry");
    }

    // ------------------------------------------------------------------ helpers

    private static byte[] sample(String set, String file) throws Exception {
        return Files.readAllBytes(Samples.dir().resolve(set).resolve(file));
    }

    /** The workbook with only {@code keep} left, the first one renamed to {@code rename} when given. */
    private static byte[] only(byte[] workbook, String keep, String rename) throws Exception {
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(workbook))) {
            for (int i = wb.getNumberOfSheets() - 1; i >= 0; i--) if (!wb.getSheetName(i).equals(keep)) wb.removeSheetAt(i);
            if (rename != null) wb.setSheetName(0, rename);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    private SubmissionResult validate(TemplateScope scope, TemplateKind kind, String name, byte[] bytes) {
        Submission.View s = fx.intake.openSubmission(run.id(), scope, "harry");
        fx.intake.addFile(s.id(), kind, name, new ByteArrayInputStream(bytes), "harry");
        return fx.intake.process(s.id(), "harry");
    }

    private SubmissionResult whole(byte[] staticBytes) {
        return validate(null, TemplateKind.STATIC, STATIC, staticBytes);
    }

    private static Set<String> keys(List<Finding> fs) {
        return fs.stream().map(f -> f.sheet() + "|" + f.row() + "|" + f.column() + "|" + f.ruleId() + "|" + f.severity())
                .collect(Collectors.toSet());
    }

    private List<StoredFinding> stored(ValidationCheck c) {
        return fx.findings.page(c.id(), FindingFilter.all(), 0, 10_000).items();
    }

    // ------------------------------------------------------------------ choosing the template

    @Test
    void membersFromTheFullStaticWorkbookGivesExactlyItsFindingsFromTheWholeWorkbookCheck() throws Exception {
        byte[] bytes = sample("with-errors", STATIC);
        SubmissionResult one = validate(MEMBERS, TemplateKind.STATIC, STATIC, bytes);
        SubmissionResult all = whole(bytes);

        ValidationCheck c = one.check();
        assertEquals(TemplateKind.STATIC, c.scopeKind());
        assertEquals("Members", c.scopeSheet());
        assertNull(c.scopeNote());
        assertFalse(c.wholeWorkbooks());
        assertTrue(all.check().wholeWorkbooks());

        assertTrue(one.validation().findings().stream().allMatch(f -> f.sheet().equals("Members")));
        Set<String> wholeMembers = keys(all.validation().findings().stream().filter(f -> f.sheet().equals("Members")).toList());
        assertEquals(wholeMembers, keys(one.validation().findings()));
        assertEquals(8, one.validation().findings().size(), "the answer key plants 8 errors in Members");

        assertEquals(List.of("Members"), one.validation().sheets().stream().map(SheetStat::sheet).toList(), "only Members is reported");
        assertEquals(150, c.rows());
        // The employer reference finds Customer Employer_Tenant in the same file; other templates' rules do not run.
        assertEquals(List.of(), one.validation().skipped());
    }

    @Test
    void theTemplateNameIsMatchedLooselyAndStoredInTheCataloguesSpelling() throws Exception {
        Submission.View s = fx.intake.openSubmission(run.id(), new TemplateScope(TemplateKind.STATIC, "  members "), "harry");
        assertEquals(MEMBERS, s.scope());
        fx.intake.cancel(s.id(), "harry");
    }

    @Test
    void unknownTemplatesAndWorkbooksOfTheWrongKindAreRefused() throws Exception {
        ValidationException unknown = assertThrows(ValidationException.class,
                () -> fx.intake.openSubmission(run.id(), new TemplateScope(TemplateKind.STATIC, "Payroll"), "harry"));
        assertTrue(unknown.getMessage().contains("Unknown template Static > Payroll"), unknown.getMessage());
        assertThrows(ValidationException.class,
                () -> fx.intake.openSubmission(run.id(), new TemplateScope(TemplateKind.HR, "Members"), "harry"));

        Submission.View s = fx.intake.openSubmission(run.id(), MEMBERS, "harry");
        ValidationException kind = assertThrows(ValidationException.class, () -> fx.intake.addFile(s.id(), TemplateKind.HR,
                "HR.xlsx", new ByteArrayInputStream(sample("clean", "Sample HR Data Templates.xlsx")), "harry"));
        assertTrue(kind.getMessage().contains("This validation is for Static > Members"), kind.getMessage());
        fx.intake.cancel(s.id(), "harry");
    }

    // ------------------------------------------------------------------ the sheet is not in the file

    @Test
    void aMissingSheetIsReportedAndNothingRuns() throws Exception {
        Submission.View s = fx.intake.openSubmission(run.id(), MEMBERS, "harry");
        fx.intake.addFile(s.id(), TemplateKind.STATIC, "Transactional.xlsx",
                new ByteArrayInputStream(sample("clean", "Sample Transactional Data Templates.xlsx")), "harry");
        ValidationException e = assertThrows(ValidationException.class, () -> fx.intake.process(s.id(), "harry"));
        assertTrue(e.getMessage().startsWith("Sheet 'Members' is not in 'Transactional.xlsx'. Its sheets are: TRIAL BALANCE, "),
                e.getMessage());
        assertTrue(e.getMessage().endsWith("Nothing was validated."), e.getMessage());

        assertEquals(List.of(), fx.findings.checks(run.id()), "no check is recorded");
        assertEquals(List.of(), fx.intake.datasets(run.id()), "no dataset is recorded");
        assertThrows(NotFoundException.class, () -> fx.intake.submission(s.id()), "the workspace is destroyed");
        assertTrue(fx.audit.list("SUBMISSION", s.id(), 10).stream().anyMatch(a -> a.action().equals("SUBMISSION_REFUSED")));
    }

    // ------------------------------------------------------------------ a workbook with just that sheet

    @Test
    void aWorkbookWithJustMembersListsTheEmployerReferenceAsNotChecked() throws Exception {
        byte[] full = sample("with-errors", STATIC);
        SubmissionResult r = validate(MEMBERS, TemplateKind.STATIC, "Members.xlsx", only(full, "Members", null));
        assertEquals(keys(validate(MEMBERS, TemplateKind.STATIC, STATIC, full).validation().findings()), keys(r.validation().findings()));
        List<SkippedRule> skipped = r.validation().skipped();
        assertEquals(1, skipped.size(), skipped.toString());
        assertEquals("members.employer", skipped.get(0).ruleId());
        assertEquals("Needs template 'Customer Employer_Tenant' in the same validation", skipped.get(0).reason());
    }

    @Test
    void aLoneSheetUnderAnotherNameIsValidatedAsTheTemplateWhenItsCaptionsMatch() throws Exception {
        byte[] full = sample("with-errors", STATIC);
        SubmissionResult named = validate(MEMBERS, TemplateKind.STATIC, "Members.xlsx", only(full, "Members", null));
        SubmissionResult lone = validate(MEMBERS, TemplateKind.STATIC, "Export.xlsx", only(full, "Members", "Sheet1"));

        // The sample's AA caption is "Service No."; the official template's is "Staff No.": 59 of 60 still match.
        assertEquals("Sheet 'Sheet1' was validated as Members: 59 of 60 template column captions found", lone.check().scopeNote());
        assertTrue(lone.validation().findings().stream().allMatch(f -> f.sheet().equals("Members")), "findings name the template");
        // Same findings as the sheet under its own name, so the Members Template Setup was applied too.
        assertEquals(keys(named.validation().findings()), keys(lone.validation().findings()));
    }

    @Test
    void aLoneSheetThatIsNotTheTemplateIsRefused() throws Exception {
        byte[] loans = only(sample("clean", STATIC), "Loans", "Sheet1");
        Submission.View s = fx.intake.openSubmission(run.id(), MEMBERS, "harry");
        fx.intake.addFile(s.id(), TemplateKind.STATIC, "Export.xlsx", new ByteArrayInputStream(loans), "harry");
        ValidationException e = assertThrows(ValidationException.class, () -> fx.intake.process(s.id(), "harry"));
        assertTrue(e.getMessage().startsWith("'Export.xlsx' has one sheet, 'Sheet1', and it is not the Members template: "), e.getMessage());
        assertEquals(List.of(), fx.findings.checks(run.id()));
    }

    // ------------------------------------------------------------------ waivers and the run's gates

    @Test
    void waiversCarryOverFromTheLatestCheckThatCoveredEachSheet() throws Exception {
        byte[] bytes = sample("with-errors", STATIC);
        ValidationCheck first = whole(bytes).check();
        StoredFinding member = stored(first).stream().filter(f -> f.sheet().equals("Members")).findFirst().orElseThrow();
        StoredFinding other = stored(first).stream().filter(f -> !f.sheet().equals("Members")).findFirst().orElseThrow();
        for (StoredFinding f : List.of(member, other)) {
            fx.findings.requestWaiver(f.id(), "Confirmed with the client; corrected in Business Central after go-live", "harry");
            fx.findings.decideWaiver(f.id(), true, "Agreed", "rachel");
        }

        ValidationCheck membersOnly = validate(MEMBERS, TemplateKind.STATIC, STATIC, bytes).check();
        assertEquals(Set.of(member.matchKey()), waivedKeys(membersOnly), "the Members waiver carries into the Members check");

        // A later whole-workbook check keeps both: Members from the Members check, the other sheet from check 1.
        ValidationCheck again = whole(bytes).check();
        assertEquals(Set.of(member.matchKey(), other.matchKey()), waivedKeys(again));
    }

    private Set<String> waivedKeys(ValidationCheck c) {
        return stored(c).stream().filter(f -> f.status() == FindingStatus.WAIVED).map(StoredFinding::matchKey).collect(Collectors.toSet());
    }

    @Test
    void aCheckOfOneTemplateNeverStandsForTheRun() throws Exception {
        ValidationCheck all = whole(sample("clean", STATIC)).check();
        ValidationCheck members = validate(MEMBERS, TemplateKind.STATIC, STATIC, sample("with-errors", STATIC)).check();
        assertTrue(members.checkNo() > all.checkNo());
        assertEquals(all.id(), fx.reporting.summary(run.id()).latestCheck().id(),
                "readiness and sign-off read the latest whole-workbook check");
    }

    // ------------------------------------------------------------------ the trial balance

    @Test
    void theTrialBalanceTemplateAlsoReconcilesWithTheBalanceSheetsInItsFile() throws Exception {
        String name = "Sample Transactional Data Templates.xlsx";
        byte[] bytes = sample("clean", name);
        SubmissionResult tb = validate(new TemplateScope(TemplateKind.TRANSACTIONAL, "TRIAL BALANCE"), TemplateKind.TRANSACTIONAL, name, bytes);
        SubmissionResult all = validate(null, TemplateKind.TRANSACTIONAL, name, bytes);

        assertEquals(List.of("TRIAL BALANCE"), tb.validation().sheets().stream().map(SheetStat::sheet).toList());
        assertFalse(fx.recon.lines(tb.check().id()).isEmpty());
        assertEquals(fx.recon.lines(all.check().id()).size(), fx.recon.lines(tb.check().id()).size(),
                "every control finds its balance sheets in the same file");
        assertTrue(tb.validation().skipped().stream().noneMatch(sk -> sk.ruleId().startsWith("recon.")), tb.validation().skipped().toString());
    }
}
