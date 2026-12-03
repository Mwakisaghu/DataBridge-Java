package com.databridge.core.setup;

import com.databridge.core.domain.TemplateKind;
import com.databridge.core.validation.RuleDef;
import com.fasterxml.jackson.databind.DeserializationFeature;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * The templates DataBridge knows: the sheets of the shipped template workbooks (Static, HR, Transactional),
 * plus any Template Setup sheet that is not one of them (listed under {@link TemplateKind#OTHER}).
 * Used to pick one template to validate.
 */
public final class TemplateCatalogue {

    private static final String RESOURCE = "/setup/templates/catalogue.json";

    /** The shipped catalogue file. */
    public record Shipped(String about, List<Workbook> workbooks) { }
    public record Workbook(TemplateKind kind, String title, List<Sheet> sheets) { }
    /** {@code captions} are the template's column captions, used to recognise a lone sheet saved under another name. */
    public record Sheet(String sheetName, String tableName, Integer tableId, List<String> captions) {
        public Sheet {
            captions = captions == null ? List.of() : List.copyOf(captions);
        }
    }

    /**
     * One template. {@code rules} counts the enabled Rule Setup rules on the sheet; {@code needs} lists the other
     * templates those rules look up, which cannot be checked from this sheet alone.
     */
    public record Entry(TemplateKind kind, String sheetName, String tableName, Integer tableId, int rules,
                        List<String> needs, boolean templateSetup) { }
    public record Group(TemplateKind kind, String title, List<Entry> templates) { }

    private final List<Workbook> workbooks;

    private TemplateCatalogue(List<Workbook> workbooks) {
        this.workbooks = List.copyOf(workbooks);
    }

    /** The catalogue shipped with DataBridge. */
    public static TemplateCatalogue shipped() {
        try (InputStream in = TemplateCatalogue.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new SetupException("The template catalogue " + RESOURCE + " is missing");
            Shipped s = SetupLoader.mapper().copy()
                    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
                    .readValue(in, Shipped.class);
            return of(s.workbooks());
        } catch (IOException e) {
            throw new SetupException("The template catalogue " + RESOURCE + " could not be read: " + e.getMessage());
        }
    }

    public static TemplateCatalogue of(List<Workbook> workbooks) {
        for (Workbook w : workbooks) {
            if (w.kind() == null || w.sheets() == null) throw new SetupException("Every catalogue workbook needs a kind and sheets");
            for (Sheet s : w.sheets()) {
                if (s.sheetName() == null || s.sheetName().isBlank()) throw new SetupException("A catalogue sheet has no name in " + w.kind());
            }
        }
        return new TemplateCatalogue(workbooks);
    }

    public List<Workbook> workbooks() {
        return workbooks;
    }

    /**
     * The templates grouped by workbook, in catalogue order, with Template Setup details (table name and ID where
     * the template has no package header) and the enabled rules that apply to each sheet.
     */
    public List<Group> groups(TemplateSetup setup, List<RuleDef> rules) {
        Map<String, SheetSetup> setups = new LinkedHashMap<>();
        if (setup != null) for (SheetSetup s : setup.all()) setups.put(key(s.getSheetName()), s);

        List<Group> out = new ArrayList<>();
        for (Workbook w : workbooks) {
            List<Entry> entries = new ArrayList<>();
            for (Sheet s : w.sheets()) {
                SheetSetup ss = setups.remove(key(s.sheetName()));
                entries.add(entry(w.kind(), s.sheetName(), s.tableName(), s.tableId(), ss, rules));
            }
            out.add(new Group(w.kind(), w.title(), List.copyOf(entries)));
        }
        if (!setups.isEmpty()) {
            List<Entry> other = new ArrayList<>();
            for (SheetSetup ss : setups.values()) other.add(entry(TemplateKind.OTHER, ss.getSheetName(), null, null, ss, rules));
            out.add(new Group(TemplateKind.OTHER, "Other templates (Template Setup)", List.copyOf(other)));
        }
        return List.copyOf(out);
    }

    /** The catalogued sheet of a workbook kind (case and spacing ignored); empty for Template Setup-only sheets. */
    public Optional<Sheet> sheet(TemplateKind kind, String sheetName) {
        String k = key(sheetName);
        for (Workbook w : workbooks) {
            if (w.kind() != kind) continue;
            for (Sheet s : w.sheets()) if (key(s.sheetName()).equals(k)) return Optional.of(s);
        }
        return Optional.empty();
    }

    /** One template by workbook kind and sheet name (case and spacing ignored). */
    public Optional<Entry> find(TemplateKind kind, String sheetName, TemplateSetup setup, List<RuleDef> rules) {
        String k = key(sheetName);
        for (Group g : groups(setup, rules)) {
            if (g.kind() != kind) continue;
            for (Entry e : g.templates()) if (key(e.sheetName()).equals(k)) return Optional.of(e);
        }
        return Optional.empty();
    }

    private static Entry entry(TemplateKind kind, String sheet, String tableName, Integer tableId, SheetSetup ss,
                               List<RuleDef> rules) {
        String name = tableName, k = key(sheet);
        Integer id = tableId;
        if (ss != null) {
            if (ss.getTableName() != null && !ss.getTableName().isBlank()) name = name == null ? ss.getTableName() : name;
            if (ss.getTableId() != null) id = id == null ? ss.getTableId() : id;
        }
        int count = 0;
        TreeSet<String> needs = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (rules != null) {
            for (RuleDef r : rules) {
                if (!r.isEnabled() || r.getSheet() == null || !key(r.getSheet()).equals(k)) continue;
                count++;
                String t = r.getTargetSheet();
                if (t != null && !t.isBlank() && !key(t).equals(k)) needs.add(t);
            }
        }
        return new Entry(kind, sheet, name, id, count, List.copyOf(needs), ss != null);
    }

    private static String key(String s) {
        return TemplateSetup.normalise(s == null ? "" : s).toLowerCase(Locale.ROOT);
    }
}
