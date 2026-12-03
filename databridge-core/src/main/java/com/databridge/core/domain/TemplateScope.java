package com.databridge.core.domain;

import java.util.Locale;

/** One template to validate on its own: a sheet of a template workbook, e.g. STATIC / Members. */
public record TemplateScope(TemplateKind kind, String sheet) {

    /** "Static > Members". */
    public String label() {
        String k = kind == null ? "" : kind.name().charAt(0) + kind.name().substring(1).toLowerCase(Locale.ROOT);
        return k + " > " + sheet;
    }
}
