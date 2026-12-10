package com.qai.common.io;

import java.util.ArrayList;
import java.util.List;

/**
 * RFC 4180 CSV (comma separator, double-quote quoting, CRLF or LF line ends, quoted fields may span lines).
 * Values written by {@link #write} are protected against spreadsheet formula injection.
 */
public final class Csv {

    private Csv() {}

    /** Parses all records. Throws IllegalArgumentException for an unterminated quote or a record bound breach. */
    public static List<List<String>> parse(String text, int maxRecords) {
        List<List<String>> records = new ArrayList<>();
        List<String> record = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        boolean any = false;
        String s = text.startsWith("﻿") ? text.substring(1) : text;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    field.append(c);
                }
                continue;
            }
            switch (c) {
                case '"' -> {
                    quoted = true;
                    any = true;
                }
                case ',' -> {
                    record.add(field.toString());
                    field.setLength(0);
                    any = true;
                }
                case '\r' -> {
                    // handled with the following \n (a lone \r also ends the record)
                    if (i + 1 < s.length() && s.charAt(i + 1) == '\n') i++;
                    any = endRecord(records, record, field, any, maxRecords);
                    record = new ArrayList<>();
                }
                case '\n' -> {
                    any = endRecord(records, record, field, any, maxRecords);
                    record = new ArrayList<>();
                }
                default -> {
                    field.append(c);
                    any = true;
                }
            }
        }
        if (quoted) throw new IllegalArgumentException(
            "Unterminated quoted field"
        );
        endRecord(records, record, field, any, maxRecords);
        return records;
    }

    private static boolean endRecord(
        List<List<String>> records,
        List<String> record,
        StringBuilder field,
        boolean any,
        int maxRecords
    ) {
        if (any || field.length() > 0) {
            record.add(field.toString());
            if (records.size() >= maxRecords) {
                throw new IllegalArgumentException(
                    "More than " + maxRecords + " records"
                );
            }
            records.add(record);
        }
        field.setLength(0);
        return false;
    }

    /** One CSV document (CRLF line ends, every field quoted when needed, formula-like values neutralised). */
    public static String write(List<List<String>> rows) {
        StringBuilder out = new StringBuilder();
        for (List<String> row : rows) {
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) out.append(',');
                String v = safeCell(row.get(i));
                if (
                    v.indexOf(',') >= 0 ||
                    v.indexOf('"') >= 0 ||
                    v.indexOf('\n') >= 0 ||
                    v.indexOf('\r') >= 0
                ) {
                    out.append('"').append(v.replace("\"", "\"\"")).append('"');
                } else {
                    out.append(v);
                }
            }
            out.append("\r\n");
        }
        return out.toString();
    }

    /**
     * Spreadsheet applications evaluate cells starting with = + - @ (and tab/CR) as formulas: such values get a
     * leading apostrophe. {@link #unsafeCell} reverses it on import.
     */
    public static String safeCell(String value) {
        if (value == null || value.isEmpty()) return "";
        char c = value.charAt(0);
        return c == '=' ||
            c == '+' ||
            c == '-' ||
            c == '@' ||
            c == '\t' ||
            c == '\r'
            ? "'" + value
            : value;
    }

    public static String unsafeCell(String value) {
        if (value == null) return "";
        if (value.length() > 1 && value.charAt(0) == '\'') {
            char c = value.charAt(1);
            if (
                c == '=' ||
                c == '+' ||
                c == '-' ||
                c == '@' ||
                c == '\t' ||
                c == '\r'
            ) {
                return value.substring(1);
            }
        }
        return value;
    }
}
