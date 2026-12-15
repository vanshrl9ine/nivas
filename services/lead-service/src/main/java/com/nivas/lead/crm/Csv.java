package com.nivas.lead.crm;

import java.util.List;
import java.util.stream.Collectors;

/**
 * RFC 4180 cells, made safe to open in a spreadsheet.
 *
 * <p>The export contains text typed by strangers (name, message). A spreadsheet
 * treats a cell starting with {@code = + - @} as a formula, so a "name" of
 * {@code =HYPERLINK("http://evil", "click")} would become a live link, or worse,
 * in the owner's Excel. Prefixing a single quote makes it inert text. Tab and
 * carriage return are included because some spreadsheet apps strip them and then
 * evaluate what follows.
 *
 * <p>The cost is that a legitimate leading {@code +} (a phone number) shows as
 * {@code '+91...}. That is the accepted trade-off of the OWASP guidance: the
 * exporter cannot tell a phone number from an attack in general.
 */
public final class Csv {

    private Csv() {
    }

    public static String row(List<?> cells) {
        return cells.stream().map(Csv::cell).collect(Collectors.joining(",")) + "\r\n";
    }

    public static String cell(Object value) {
        if (value == null) {
            return "";
        }
        String text = value.toString();
        if (!text.isEmpty() && isFormulaTrigger(text.charAt(0))) {
            text = "'" + text;
        }
        if (text.indexOf(',') >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0
                || text.indexOf('\r') >= 0) {
            return '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }

    private static boolean isFormulaTrigger(char c) {
        return c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r';
    }
}
