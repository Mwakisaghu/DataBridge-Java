package com.databridge.core.service;

import com.databridge.core.domain.DatasetVersion;
import com.databridge.core.domain.MigrationRun;
import com.databridge.core.domain.RunState;
import com.databridge.core.domain.StoredFinding;
import com.databridge.core.domain.TemplateKind;
import com.databridge.core.domain.TemplateScope;
import com.databridge.core.domain.ValidationCheck;
import com.databridge.core.finding.Finding;
import com.databridge.core.finding.FindingStatus;
import com.databridge.core.finding.Severity;
import com.databridge.core.finding.ValueMasker;
import com.databridge.core.port.CheckRepository;
import com.databridge.core.port.DatasetRepository;
import com.databridge.core.port.FindingRepository;
import com.databridge.core.run.Outcome;
import com.databridge.core.run.RunStatus;
import com.databridge.core.schema.FieldDef;
import com.databridge.core.schema.SchemaExtractor;
import com.databridge.core.schema.TableSchema;
import com.databridge.core.schema.WorkbookSchema;
import com.databridge.core.setup.DataBridgeSetup;
import com.databridge.core.setup.EffectiveSetup;
import com.databridge.core.setup.TemplateCatalogue;
import com.databridge.core.setup.TemplateSetup;
import com.databridge.core.validation.RuleDef;
import com.databridge.core.validation.SheetStat;
import com.databridge.core.validation.SheetData;
import com.databridge.core.validation.ValidationResult;
import com.databridge.core.validation.Validator;
import com.databridge.core.validation.WorkbookReader;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Takes in template workbooks for a run and validates them.
 *
 * <p>Workbooks arrive in a <em>submission</em>: each is streamed into the submission's workspace
 * (size-limited, SHA-256 hashed). Processing reads every workbook, records one Dataset Version
 * per workbook (metadata and structure only), validates all of them together, so that references
 * across workbooks are checked, stores the findings with masked values, and lets the workspace
 * be destroyed. A workbook that cannot be read is recorded as ERROR, and the check then ends in
 * ERROR: never in a pass.
 *
 * <p>{@link #intake} is a submission of one workbook, kept for single uploads.
 */
public final class IntakeService {

    private static final int MAX_FILE_NAME = 260;
    private static final int MAX_ERROR = 1000;

    private final MigrationService migrations;
    private final DatasetRepository datasets;
    private final SetupService setups;
    private final RuleService rules;
    private final CheckRepository checks;
    private final FindingRepository findings;
    private final com.databridge.core.workspace.WorkspaceManagers workspaces;
    private final AuditLog audit;
    private final Clock clock;
    private final ReconciliationService recon;
    private final ObjectMapper json = new ObjectMapper();
    /** The templates that can be validated one at a time. */
    private final TemplateCatalogue catalogue = TemplateCatalogue.shipped();
    /** A lone sheet under another name is accepted as the template when this share of its captions is found. */
    static final double MIN_CAPTION_MATCH = 0.9;
    private final Map<String, Submission> open = new ConcurrentHashMap<>();

    public IntakeService(MigrationService migrations, DatasetRepository datasets, SetupService setups, RuleService rules,
                         CheckRepository checks, FindingRepository findings,
                         com.databridge.core.workspace.WorkspaceManagers workspaces, AuditLog audit, Clock clock) {
        this(migrations, datasets, setups, rules, checks, findings, workspaces, audit, clock, null);
    }

    /** With {@code recon}, every submission is also reconciled (trial balance and control accounts). */
    public IntakeService(MigrationService migrations, DatasetRepository datasets, SetupService setups, RuleService rules,
                         CheckRepository checks, FindingRepository findings,
                         com.databridge.core.workspace.WorkspaceManagers workspaces, AuditLog audit, Clock clock,
                         ReconciliationService recon) {
        this.recon = recon;
        this.migrations = migrations;
        this.datasets = datasets;
        this.setups = setups;
        this.rules = rules;
        this.checks = checks;
        this.findings = findings;
        this.workspaces = workspaces;
        this.audit = audit;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ submissions

    public Submission.View openSubmission(String runId, String actor) {
        return openSubmission(runId, null, actor);
    }

    /**
     * Opens a submission. With a {@code scope}, only that template (a sheet of a template workbook) is validated;
     * without one, whole workbooks are validated together as before.
     */
    public Submission.View openSubmission(String runId, TemplateScope scope, String actor) {
        String who = AuditLog.actor(actor);
        MigrationRun run = openRun(runId);
        TemplateScope known = scope == null ? null : knownTemplate(scope);
        Submission s = new Submission(UUID.randomUUID().toString(), run.id(), known, who, now(),
                workspaces.forSetup(setups.effective().general()).open());
        open.put(s.id, s);
        return s.view();
    }

    public Submission.View submission(String id) {
        return live(id).view();
    }

    /**
     * Streams a workbook into the submission, replacing any earlier one of the same kind. A file
     * name that is not a workbook is refused; a file that is too large or empty is recorded with
     * its error and reported as an ERROR dataset when the submission is processed.
     */
    public Submission.File addFile(String submissionId, TemplateKind kind, String fileName, InputStream content, String actor) {
        AuditLog.actor(actor);
        if (kind == null) throw new ValidationException("Template kind is required (STATIC, TRANSACTIONAL, HR or OTHER)");
        String name = displayName(fileName);
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".xlsx") && !lower.endsWith(".xlsm")) {
            throw new ValidationException("Only .xlsx or .xlsm workbooks are accepted");
        }
        Submission s = live(submissionId);
        if (s.scope != null && kind != s.scope.kind()) {
            throw new ValidationException("This validation is for " + s.scope.label() + ": send the " + label(s.scope.kind())
                    + " workbook, or a workbook with just that sheet (this file was sent as " + label(kind) + ")");
        }
        long limit = (long) setups.effective().general().getMaxUploadMb() * 1024 * 1024;
        synchronized (s) {
            Path target = s.workspace.file(kind.name().toLowerCase(Locale.ROOT) + ".xlsx");
            long[] size = {0};
            Submission.File f;
            try {
                f = new Submission.File(kind, name, copyLimited(content, target, limit, size), size[0], null);
            } catch (ValidationException | IOException e) {
                f = new Submission.File(kind, name, null, size[0], e.getMessage());
            }
            s.files.put(kind, f);
            s.paths.put(kind, target);
            return f;
        }
    }

    /** Reads, records and validates every workbook of the submission, then destroys its files. */
    public SubmissionResult process(String submissionId, String actor) {
        String who = AuditLog.actor(actor);
        Submission s = live(submissionId);
        synchronized (s) {
            try {
                if (s.files.isEmpty()) throw new ValidationException("Add at least one workbook before processing");
                if (s.scope != null) return processTemplate(s, who);
                MigrationRun run = openRun(s.runId);
                EffectiveSetup setup = setups.effective();
                DataBridgeSetup g = setup.general();
                SchemaExtractor extractor = new SchemaExtractor(setup.templates(), g.getCaptionScanRows());

                List<IntakeResult> recorded = new ArrayList<>();
                List<SheetData> sheets = new ArrayList<>();
                boolean anyError = false;
                for (Submission.File f : s.files.values()) {
                    Path path = s.paths.get(f.kind());
                    Outcome<List<SheetData>> read = f.error() != null
                            ? Outcome.error("intake", new ValidationException(f.error()))
                            : Outcome.run("intake", () -> {
                                WorkbookSchema schema = extractor.extract(path);
                                return WorkbookReader.read(path, new WorkbookSchema(f.fileName(), schema.sheets()), f.kind());
                            });
                    WorkbookSchema schema = read.isSuccess()
                            ? new WorkbookSchema(f.fileName(), read.value().stream().map(SheetData::schema).toList()) : null;
                    if (read.isSuccess()) sheets.addAll(read.value());
                    else anyError = true;
                    recorded.add(new IntakeResult(record(run, f, read, schema, who), schema));
                }

                Outcome<ValidationResult> v = Outcome.run("validate",
                        () -> new Validator(rules.effective(), new ValueMasker(g.getFindingValueMode())).validate(sheets));
                ValidationResult result = v.isSuccess() ? v.value() : new ValidationResult(List.of(), List.of(), List.of());
                String error = v.error().orElse(null);
                com.databridge.core.recon.ReconResult rec = com.databridge.core.recon.ReconResult.none();
                if (recon != null && v.isSuccess()) {
                    Outcome<com.databridge.core.recon.ReconResult> o = Outcome.run("reconcile", () -> recon.reconcile(sheets));
                    if (o.isSuccess()) {
                        rec = o.value();
                        result = Validator.combine(sheets, result, rec.findings(), rec.skipped());
                    } else {
                        error = o.error().orElse("Reconciliation failed");
                    }
                }
                ValidationCheck check = saveCheck(run, recorded, result, anyError, error, who, null, null);
                if (!rec.lines().isEmpty()) recon.save(check.id(), run.id(), rec.lines());
                audit.record(who, "CHECK_COMPLETED", "CHECK", check.id(), "Check " + check.checkNo() + ": " + check.status()
                        + ", " + check.rows() + " row(s), " + check.critical() + " critical, " + check.warning()
                        + " warning(s), readiness " + check.readiness().movePointRight(2).setScale(1, RoundingMode.HALF_UP) + "%");
                return new SubmissionResult(recorded, check, result);
            } finally {
                close(s);
            }
        }
    }

    /** Destroys a submission's files without processing them. */
    public void cancel(String submissionId, String actor) {
        AuditLog.actor(actor);
        Submission s = open.get(submissionId);
        if (s != null) close(s);
    }

    /** Closes submissions whose workspace has expired; returns how many. */
    public int sweepSubmissions() {
        Instant now = clock.instant();
        int n = 0;
        for (Submission s : List.copyOf(open.values())) {
            if (!s.workspace.expiresAt().isAfter(now)) {
                close(s);
                n++;
            }
        }
        return n;
    }

    /** A one-workbook submission: upload, record and validate in a single step. */
    public IntakeResult intake(String runId, TemplateKind kind, String fileName, InputStream content, String actor) {
        if (kind == null) throw new ValidationException("Template kind is required (STATIC, TRANSACTIONAL, HR or OTHER)");
        String name = displayName(fileName);
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".xlsx") && !lower.endsWith(".xlsm")) {
            throw new ValidationException("Only .xlsx or .xlsm workbooks are accepted");
        }
        Submission.View s = openSubmission(runId, actor);
        try {
            addFile(s.id(), kind, name, content, actor);
        } catch (RuntimeException e) {
            cancel(s.id(), actor);
            throw e;
        }
        return process(s.id(), actor).datasets().get(0);
    }

    /** The result of the most recent processing for a single upload, with its check. */
    public SubmissionResult intakeChecked(String runId, TemplateKind kind, String fileName, InputStream content, String actor) {
        Submission.View s = openSubmission(runId, actor);
        try {
            addFile(s.id(), kind, fileName, content, actor);
        } catch (RuntimeException e) {
            cancel(s.id(), actor);
            throw e;
        }
        return process(s.id(), actor);
    }

    public List<DatasetVersion> datasets(String runId) {
        return datasets.listByRun(migrations.run(runId).id());
    }

    public DatasetVersion dataset(String id) {
        return datasets.find(id).orElseThrow(() -> new NotFoundException("Dataset", id));
    }

    // ------------------------------------------------------------------ internals

    private DatasetVersion record(MigrationRun run, Submission.File f, Outcome<?> read, WorkbookSchema schema, String who) {
        int version = datasets.maxVersion(run.id(), f.kind()) + 1;
        DatasetVersion d = new DatasetVersion(
                UUID.randomUUID().toString(), run.id(), f.kind(), version, f.fileName(), f.sha256(), f.sizeBytes(),
                schema == null ? 0 : schema.sheets().size(),
                schema == null ? 0 : schema.sheets().stream().mapToInt(t -> t.warnings().size()).sum(),
                read.status(),
                read.error().map(e -> e.length() > MAX_ERROR ? e.substring(0, MAX_ERROR) : e).orElse(null),
                schema == null ? null : toJson(schema), now(), who);
        datasets.insert(d);
        String summary = f.kind() + " v" + version + ": " + (read.isSuccess()
                ? d.sheetCount() + " sheet(s), " + d.warningCount() + " warning(s), " + d.sizeBytes() + " bytes, sha256 "
                  + shortHash(d.sha256())
                : "ERROR " + d.error());
        audit.record(who, "DATASET_UPLOADED", "DATASET", d.id(), summary);
        return d;
    }

    private ValidationCheck saveCheck(MigrationRun run, List<IntakeResult> recorded, ValidationResult result,
                                      boolean anyError, String error, String who, TemplateScope scope, String scopeNote) {
        int critical = (int) result.count(Severity.CRITICAL);
        RunStatus status = anyError || error != null ? RunStatus.ERROR : critical > 0 ? RunStatus.FAILED : RunStatus.SUCCEEDED;
        String id = UUID.randomUUID().toString();
        List<ValidationCheck> earlier = checks.listByRun(run.id());
        ValidationCheck check = new ValidationCheck(id, run.id(), checks.maxCheckNo(run.id()) + 1, status,
                String.join(",", recorded.stream().map(r -> r.dataset().id()).toList()), result.rows(), critical,
                (int) result.count(Severity.WARNING), (int) result.count(Severity.INFO),
                BigDecimal.valueOf(result.readiness()).setScale(4, RoundingMode.HALF_UP),
                toJson(result.sheets()), toJson(result.skipped()),
                error == null && anyError ? "One or more workbooks could not be read" : error, now(), who,
                scope == null ? null : scope.kind(), scope == null ? null : scope.sheet(), scopeNote);
        checks.insert(check);

        // Waivers carry over from the latest earlier check that covered the same sheet: a check of one template
        // must neither revive nor drop the waivers of the other sheets.
        Map<String, ValidationCheck> owner = new HashMap<>();
        for (ValidationCheck c : earlier) for (String sheet : covered(c)) owner.putIfAbsent(sheet, c);
        Map<String, StoredFinding> waived = new HashMap<>();
        Map<String, Integer> waivedIn = new HashMap<>();
        for (ValidationCheck c : new java.util.LinkedHashSet<>(owner.values())) {
            for (StoredFinding f : findings.list(c.id(),
                    new com.databridge.core.domain.FindingFilter(null, FindingStatus.WAIVED, null, null), 0, Integer.MAX_VALUE)) {
                if (owner.get(sheetKey(f.kind(), f.sheet())) != c) continue;
                waived.put(f.matchKey(), f);
                waivedIn.put(f.matchKey(), c.checkNo());
            }
        }
        List<StoredFinding> rows = new ArrayList<>();
        for (Finding f : result.findings()) {
            StoredFinding sf = StoredFinding.of(UUID.randomUUID().toString(), id, run.id(), f);
            StoredFinding w = waived.get(sf.matchKey());
            rows.add(w == null ? sf : sf.carryWaiverFrom(w, waivedIn.get(sf.matchKey())));
        }
        findings.insertAll(rows);
        return check;
    }

    // ------------------------------------------------------------------ one template

    /**
     * Validates the one template of a scoped submission: finds its sheet in the file (or accepts a lone sheet whose
     * captions match), reads it with any sheets its rules look up, and applies only that template's checks and rules.
     * When the template cannot be found nothing is recorded: the submission is refused with the reason.
     */
    private SubmissionResult processTemplate(Submission s, String who) {
        TemplateScope scope = s.scope;
        Submission.File f = s.files.get(scope.kind());
        MigrationRun run = openRun(s.runId);
        if (f.error() != null) refuse(s, who, f.fileName() + ": " + f.error());
        EffectiveSetup setup = setups.effective();
        DataBridgeSetup g = setup.general();
        SchemaExtractor extractor = new SchemaExtractor(setup.templates(), g.getCaptionScanRows());
        Path path = s.paths.get(scope.kind());
        List<RuleDef> scopeRules = rules.effective().stream().filter(r -> same(r.getSheet(), scope.sheet())).toList();

        TableSchema target;
        String note = null;
        List<TableSchema> lookups = new ArrayList<>();
        try (Workbook wb = WorkbookFactory.create(path.toFile(), null, true)) {
            WorkbookSchema all = extractor.extract(wb, f.fileName());
            Optional<TableSchema> named = all.sheets().stream().filter(t -> same(t.sheetName(), scope.sheet())).findFirst();
            if (named.isPresent()) {
                target = named.get();
            } else if (wb.getNumberOfSheets() == 1) {
                TableSchema lone = all.sheets().get(0);
                List<String> expected = catalogue.sheet(scope.kind(), scope.sheet()).map(TemplateCatalogue.Sheet::captions).orElse(List.of());
                java.util.Set<String> have = new java.util.HashSet<>();
                for (FieldDef fd : lone.fields()) have.add(TemplateSetup.normalise(fd.caption()));
                long found = expected.stream().filter(c -> have.contains(TemplateSetup.normalise(c))).count();
                if (expected.isEmpty() || found < Math.ceil(expected.size() * MIN_CAPTION_MATCH)) {
                    refuse(s, who, "'" + f.fileName() + "' has one sheet, '" + lone.sheetName() + "', and it is not the "
                            + scope.sheet() + " template: " + found + " of " + expected.size() + " of its column captions were found"
                            + (expected.isEmpty() ? " (no captions are known for this template, so the sheet must be named '" + scope.sheet() + "')" : ""));
                }
                target = extractor.extractSheetAs(wb, 0, scope.sheet());
                note = "Sheet '" + lone.sheetName() + "' was validated as " + scope.sheet() + ": " + found + " of "
                        + expected.size() + " template column captions found";
            } else {
                List<String> names = all.sheets().stream().map(TableSchema::sheetName).toList();
                refuse(s, who, "Sheet '" + scope.sheet() + "' is not in '" + f.fileName() + "'. Its sheets are: "
                        + String.join(", ", names.size() > 30 ? names.subList(0, 30) : names) + (names.size() > 30 ? ", ..." : "")
                        + ". Nothing was validated.");
                return null; // unreachable: refuse throws
            }
            // Sheets the template's rules (and, for the trial balance, its reconciliation) look values up in.
            final TableSchema chosen = target;
            for (String needed : lookupSheets(scope, scopeRules)) {
                all.sheets().stream().filter(t -> same(t.sheetName(), needed) && t != chosen).findFirst().ifPresent(lookups::add);
            }
        } catch (ValidationException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            refuse(s, who, "'" + f.fileName() + "' could not be opened as a workbook: " + e.getMessage());
            return null;
        }

        String renamedFrom = same(target.sheetName(), scope.sheet()) ? null : target.sheetName();
        List<TableSchema> toRead = new ArrayList<>();
        toRead.add(target);
        toRead.addAll(lookups);
        Outcome<List<SheetData>> read = Outcome.run("intake", () -> {
            List<SheetData> data = new ArrayList<>(WorkbookReader.read(path, new WorkbookSchema(f.fileName(), toRead), f.kind()));
            if (renamedFrom != null) {
                SheetData lone = data.get(0);
                data.set(0, new SheetData(lone.kind(), lone.schema().withSheetName(scope.sheet()), lone.rows()));
            }
            return data;
        });
        WorkbookSchema schema = read.isSuccess()
                ? new WorkbookSchema(f.fileName(), read.value().stream().map(SheetData::schema).toList()) : null;
        List<IntakeResult> recorded = List.of(new IntakeResult(record(run, f, read, schema, who), schema));
        List<SheetData> checked = read.isSuccess() ? List.of(read.value().get(0)) : List.of();
        List<SheetData> lookupData = read.isSuccess() ? read.value().subList(1, read.value().size()) : List.of();

        String error = null;
        ValidationResult result = new ValidationResult(List.of(), List.of(), List.of());
        if (read.isSuccess()) {
            Outcome<ValidationResult> v = Outcome.run("validate",
                    () -> new Validator(scopeRules, new ValueMasker(g.getFindingValueMode())).validate(checked, lookupData));
            if (v.isSuccess()) result = v.value();
            else error = v.error().orElse("Validation failed");
        }
        com.databridge.core.recon.ReconResult rec = com.databridge.core.recon.ReconResult.none();
        if (error == null && read.isSuccess() && isTrialBalance(scope)) {
            Outcome<com.databridge.core.recon.ReconResult> o = Outcome.run("reconcile", () -> recon.reconcile(read.value()));
            if (o.isSuccess()) {
                rec = o.value();
                result = Validator.combine(checked, result, rec.findings(), rec.skipped());
            } else {
                error = o.error().orElse("Reconciliation failed");
            }
        }
        ValidationCheck check = saveCheck(run, recorded, result, !read.isSuccess(), error, who, scope, note);
        if (!rec.lines().isEmpty()) recon.save(check.id(), run.id(), rec.lines());
        audit.record(who, "CHECK_COMPLETED", "CHECK", check.id(), "Check " + check.checkNo() + " of " + scope.label() + ": "
                + check.status() + ", " + check.rows() + " row(s), " + check.critical() + " critical, " + check.warning()
                + " warning(s), readiness " + check.readiness().movePointRight(2).setScale(1, RoundingMode.HALF_UP) + "%"
                + (note == null ? "" : "; " + note));
        return new SubmissionResult(recorded, check, result);
    }

    /** Refuses a scoped submission without recording anything but the audit entry; the caller's finally closes it. */
    private void refuse(Submission s, String who, String reason) {
        audit.record(who, "SUBMISSION_REFUSED", "SUBMISSION", s.id, s.scope.label() + ": " + reason);
        throw new ValidationException(reason);
    }

    private TemplateScope knownTemplate(TemplateScope scope) {
        if (scope.kind() == null || scope.sheet() == null || scope.sheet().isBlank()) {
            throw new ValidationException("Choose a template: its workbook (STATIC, HR or TRANSACTIONAL) and sheet");
        }
        EffectiveSetup setup = setups.effective();
        return catalogue.find(scope.kind(), scope.sheet(), setup.templates(), rules.effective())
                .map(e -> new TemplateScope(e.kind(), e.sheetName()))
                .orElseThrow(() -> new ValidationException("Unknown template " + scope.label()
                        + ". The templates DataBridge knows are listed at GET /api/templates."));
    }

    private List<String> lookupSheets(TemplateScope scope, List<RuleDef> scopeRules) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (RuleDef r : scopeRules) {
            if (r.isEnabled() && r.getTargetSheet() != null && !same(r.getTargetSheet(), scope.sheet())) out.add(r.getTargetSheet());
        }
        if (isTrialBalance(scope)) {
            for (com.databridge.core.recon.ControlDef c : recon.effective().getControls()) {
                if (!c.isEnabled()) continue;
                for (com.databridge.core.recon.SourceDef src : c.getSources()) out.add(src.getSheet());
            }
        }
        return List.copyOf(out);
    }

    private boolean isTrialBalance(TemplateScope scope) {
        if (recon == null) return false;
        var tb = recon.effective().getTrialBalance();
        return tb != null && same(tb.getSheet(), scope.sheet());
    }

    /** The sheets an earlier check covered, as kind|sheet keys: its one template, or every sheet it read. */
    private java.util.Set<String> covered(ValidationCheck c) {
        if (!c.wholeWorkbooks()) return java.util.Set.of(sheetKey(c.scopeKind().name(), c.scopeSheet()));
        java.util.Set<String> out = new java.util.HashSet<>();
        if (c.sheetsJson() == null) return out;
        try {
            for (SheetStat st : json.readValue(c.sheetsJson(), new TypeReference<List<SheetStat>>() { })) out.add(sheetKey(st.kind(), st.sheet()));
        } catch (IOException e) {
            // A check whose sheet list cannot be read covers nothing: its waivers are not carried (fail closed).
        }
        return out;
    }

    private static String sheetKey(String kind, String sheet) {
        return kind + "|" + TemplateSetup.normalise(sheet);
    }

    private static boolean same(String a, String b) {
        return a != null && b != null && TemplateSetup.normalise(a).equals(TemplateSetup.normalise(b));
    }

    private static String label(TemplateKind k) {
        return k.name().charAt(0) + k.name().substring(1).toLowerCase(Locale.ROOT);
    }

    private MigrationRun openRun(String runId) {
        MigrationRun run = migrations.run(runId);
        if (run.state() != RunState.OPEN) throw new ValidationException("Run " + run.runNo() + " is closed");
        return run;
    }

    private Submission live(String id) {
        Submission s = open.get(id);
        if (s == null) throw new NotFoundException("Submission (it may have expired or been processed)", id);
        return s;
    }

    private void close(Submission s) {
        open.remove(s.id);
        s.workspace.close();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    /** Copies at most {@code limit} bytes into {@code target}; returns the SHA-256 hex. */
    static String copyLimited(InputStream in, Path target, long limit, long[] size) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        byte[] buf = new byte[64 * 1024];
        try (DigestInputStream din = new DigestInputStream(in, md); OutputStream out = Files.newOutputStream(target)) {
            int n;
            while ((n = din.read(buf)) != -1) {
                size[0] += n;
                if (size[0] > limit) {
                    throw new ValidationException("Workbook is larger than the " + (limit / (1024 * 1024)) + " MB limit");
                }
                out.write(buf, 0, n);
            }
        }
        if (size[0] == 0) throw new ValidationException("The uploaded file is empty");
        return HexFormat.of().formatHex(md.digest());
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot serialise", e);
        }
    }

    static String displayName(String fileName) {
        String n = fileName == null ? "" : fileName.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).trim();
        if (n.isEmpty()) throw new ValidationException("A file name is required");
        return n.length() > MAX_FILE_NAME ? n.substring(n.length() - MAX_FILE_NAME) : n;
    }

    private static String shortHash(String h) {
        return h == null || h.length() < 8 ? String.valueOf(h) : h.substring(0, 4) + "..." + h.substring(h.length() - 4);
    }
}
