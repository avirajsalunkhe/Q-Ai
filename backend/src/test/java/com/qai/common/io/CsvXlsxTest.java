package com.qai.common.io;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class CsvXlsxTest {

    static final List<List<String>> ROWS = List.of(
        List.of("key", "title", "steps"),
        List.of(
            "TC-1",
            "Comma, \"quote\" and\nnewline",
            "1. Open => [OBSERVED] Shown"
        ),
        List.of("TC-2", "=HYPERLINK(\"x\")", ""),
        List.of("TC-3", "Ünïcödé ✓", "-1")
    );

    @Test
    void csvRoundTripsQuotesNewlinesAndNeutralisesFormulas() {
        String csv = Csv.write(ROWS);
        assertThat(csv).contains("'=HYPERLINK").contains("\r\n");
        List<List<String>> back = Csv.parse(csv, 100);
        assertThat(back).hasSize(4);
        assertThat(back.get(1).get(1)).isEqualTo(
            "Comma, \"quote\" and\nnewline"
        );
        assertThat(Csv.unsafeCell(back.get(2).get(1))).isEqualTo(
            "=HYPERLINK(\"x\")"
        );
        assertThat(Csv.unsafeCell(back.get(3).get(2))).isEqualTo("-1");
    }

    @Test
    void csvParsingIsBounded() {
        assertThat(Csv.parse("﻿a,b\n\n1,2\n", 10)).containsExactly(
            List.of("a", "b"),
            List.of("1", "2")
        );
        assertThatThrownBy(() -> Csv.parse("a\nb\nc\n", 2)).isInstanceOf(
            IllegalArgumentException.class
        );
        assertThatThrownBy(() -> Csv.parse("\"open", 10)).isInstanceOf(
            IllegalArgumentException.class
        );
    }

    @Test
    void xlsxRoundTrips() {
        byte[] file = Xlsx.write("Test cases", ROWS);
        assertThat(file[0]).isEqualTo((byte) 'P');
        List<List<String>> back = Xlsx.read(file, 100, 10);
        assertThat(back.get(0)).isEqualTo(ROWS.get(0));
        assertThat(back.get(1).get(1)).isEqualTo(
            "Comma, \"quote\" and\nnewline"
        );
        assertThat(Csv.unsafeCell(back.get(2).get(1))).isEqualTo(
            "=HYPERLINK(\"x\")"
        );
        assertThat(back.get(3).get(1)).isEqualTo("Ünïcödé ✓");
    }

    @Test
    void xlsxColumnReferences() {
        assertThat(Xlsx.column(0)).isEqualTo("A");
        assertThat(Xlsx.column(26)).isEqualTo("AA");
        assertThat(Xlsx.columnIndex("AB12")).isEqualTo(27);
    }

    @Test
    void xlsxRejectsNonWorkbooksAndExternalEntities() throws Exception {
        assertThatThrownBy(() ->
            Xlsx.read("not a zip".getBytes(StandardCharsets.UTF_8), 10, 10)
        ).isInstanceOf(IllegalArgumentException.class);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("xl/workbook.xml"));
            zip.write(
                (
                    "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>" +
                    "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheets>&e;</sheets></workbook>"
                ).getBytes(StandardCharsets.UTF_8)
            );
            zip.closeEntry();
        }
        assertThatThrownBy(() ->
            Xlsx.read(out.toByteArray(), 10, 10)
        ).isInstanceOf(IllegalArgumentException.class);
    }
}
