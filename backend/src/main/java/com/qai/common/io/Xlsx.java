package com.qai.common.io;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Minimal Office Open XML spreadsheet support without a third-party library: writes one worksheet of inline strings
 * and reads the first worksheet of a workbook (shared and inline strings, numbers, booleans). Reading is bounded
 * (entry count, uncompressed size, cells) and never resolves DTDs or external entities.
 */
public final class Xlsx {

    public static final String MEDIA_TYPE =
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    static final int MAX_ENTRIES = 200;
    static final long MAX_UNCOMPRESSED = 50L * 1024 * 1024;

    private Xlsx() {}

    // --- writing ---------------------------------------------------------------------------------------------------

    public static byte[] write(String sheetName, List<List<String>> rows) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            put(
                zip,
                "[Content_Types].xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                    "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                    "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                    "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
                    "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                    "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>" +
                    "</Types>"
            );
            put(
                zip,
                "_rels/.rels",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                    "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>" +
                    "</Relationships>"
            );
            put(
                zip,
                "xl/workbook.xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" " +
                    "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" +
                    "<sheets><sheet name=\"" +
                    escape(
                        sheetName.length() > 31
                            ? sheetName.substring(0, 31)
                            : sheetName
                    ) +
                    "\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"
            );
            put(
                zip,
                "xl/_rels/workbook.xml.rels",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                    "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
                    "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>" +
                    "</Relationships>"
            );
            // Style 1: bold header, wrapped text.
            put(
                zip,
                "xl/styles.xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">" +
                    "<fonts count=\"2\"><font><sz val=\"11\"/><name val=\"Calibri\"/></font>" +
                    "<font><b/><sz val=\"11\"/><name val=\"Calibri\"/></font></fonts>" +
                    "<fills count=\"1\"><fill><patternFill patternType=\"none\"/></fill></fills>" +
                    "<borders count=\"1\"><border/></borders>" +
                    "<cellStyleXfs count=\"1\"><xf/></cellStyleXfs>" +
                    "<cellXfs count=\"2\"><xf fontId=\"0\" applyAlignment=\"1\"><alignment wrapText=\"1\" vertical=\"top\"/></xf>" +
                    "<xf fontId=\"1\" applyFont=\"1\"/></cellXfs>" +
                    "</styleSheet>"
            );
            StringBuilder sheet = new StringBuilder(
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>"
            );
            for (int r = 0; r < rows.size(); r++) {
                sheet
                    .append("<row r=\"")
                    .append(r + 1)
                    .append("\">");
                List<String> row = rows.get(r);
                for (int c = 0; c < row.size(); c++) {
                    String v = Csv.safeCell(row.get(c));
                    if (v.isEmpty()) continue;
                    sheet
                        .append("<c r=\"")
                        .append(column(c))
                        .append(r + 1)
                        .append("\" t=\"inlineStr\" s=\"")
                        .append(r == 0 ? 1 : 0)
                        .append("\"><is><t xml:space=\"preserve\">")
                        .append(escape(v))
                        .append("</t></is></c>");
                }
                sheet.append("</row>");
            }
            sheet.append("</sheetData></worksheet>");
            put(zip, "xl/worksheets/sheet1.xml", sheet.toString());
        } catch (IOException e) {
            throw new IllegalStateException("xlsx write failed", e);
        }
        return bytes.toByteArray();
    }

    private static void put(
        ZipOutputStream zip,
        String name,
        String xml
    ) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    static String column(int index) {
        StringBuilder s = new StringBuilder();
        int n = index + 1;
        while (n > 0) {
            int rem = (n - 1) % 26;
            s.insert(0, (char) ('A' + rem));
            n = (n - 1) / 26;
        }
        return s.toString();
    }

    private static String escape(String v) {
        StringBuilder out = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                default -> {
                    // XML 1.0 forbids most control characters.
                    if (
                        c >= 0x20 || c == '\t' || c == '\n' || c == '\r'
                    ) out.append(c);
                }
            }
        }
        return out.toString();
    }

    // --- reading ---------------------------------------------------------------------------------------------------

    /** Rows of the first worksheet (missing cells are ""). IllegalArgumentException for anything that is not one. */
    public static List<List<String>> read(
        byte[] data,
        int maxRows,
        int maxColumns
    ) {
        Map<String, byte[]> parts = unzip(data);
        byte[] workbook = parts.get("xl/workbook.xml");
        if (workbook == null) throw new IllegalArgumentException(
            "Not an Excel workbook (xl/workbook.xml missing)"
        );
        String sheetPath = firstSheetPath(
            workbook,
            parts.get("xl/_rels/workbook.xml.rels")
        );
        byte[] sheet = parts.get(sheetPath);
        if (sheet == null) throw new IllegalArgumentException(
            "The first worksheet is missing"
        );
        List<String> shared = sharedStrings(parts.get("xl/sharedStrings.xml"));
        return cells(sheet, shared, maxRows, maxColumns);
    }

    private static Map<String, byte[]> unzip(byte[] data) {
        Map<String, byte[]> parts = new HashMap<>();
        long total = 0;
        int entries = 0;
        try (
            ZipInputStream zip = new ZipInputStream(
                new ByteArrayInputStream(data)
            )
        ) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES) throw new IllegalArgumentException(
                    "Too many entries in the workbook"
                );
                if (e.isDirectory()) continue;
                String name = e.getName();
                boolean wanted =
                    name.equals("xl/workbook.xml") ||
                    name.equals("xl/_rels/workbook.xml.rels") ||
                    name.equals("xl/sharedStrings.xml") ||
                    name.startsWith("xl/worksheets/sheet");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = zip.read(buf)) > 0) {
                    total += n;
                    if (
                        total > MAX_UNCOMPRESSED
                    ) throw new IllegalArgumentException(
                        "The workbook is too large when uncompressed"
                    );
                    if (wanted) out.write(buf, 0, n);
                }
                if (wanted) parts.put(name, out.toByteArray());
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Not a readable .xlsx file", ex);
        }
        return parts;
    }

    private static XMLStreamReader reader(
        byte[] xml
    ) throws XMLStreamException {
        XMLInputFactory f = XMLInputFactory.newFactory();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        f.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
        InputStream in = new ByteArrayInputStream(xml);
        return f.createXMLStreamReader(in);
    }

    private static String firstSheetPath(byte[] workbook, byte[] rels) {
        String rid = null;
        try {
            XMLStreamReader r = reader(workbook);
            while (r.hasNext()) {
                if (
                    r.next() == XMLStreamConstants.START_ELEMENT &&
                    "sheet".equals(r.getLocalName())
                ) {
                    for (int i = 0; i < r.getAttributeCount(); i++) {
                        if ("id".equals(r.getAttributeLocalName(i))) rid =
                            r.getAttributeValue(i);
                    }
                    break;
                }
            }
            if (rid == null || rels == null) return "xl/worksheets/sheet1.xml";
            XMLStreamReader rr = reader(rels);
            while (rr.hasNext()) {
                if (
                    rr.next() == XMLStreamConstants.START_ELEMENT &&
                    "Relationship".equals(rr.getLocalName())
                ) {
                    if (rid.equals(rr.getAttributeValue(null, "Id"))) {
                        String target = rr.getAttributeValue(null, "Target");
                        if (target == null) break;
                        String path = target.startsWith("/")
                            ? target.substring(1)
                            : "xl/" + target;
                        return path.contains("..")
                            ? "xl/worksheets/sheet1.xml"
                            : path;
                    }
                }
            }
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("Invalid workbook XML", e);
        }
        return "xl/worksheets/sheet1.xml";
    }

    private static List<String> sharedStrings(byte[] xml) {
        List<String> out = new ArrayList<>();
        if (xml == null) return out;
        try {
            XMLStreamReader r = reader(xml);
            StringBuilder current = null;
            boolean inText = false;
            boolean inPhonetic = false;
            while (r.hasNext()) {
                int ev = r.next();
                if (ev == XMLStreamConstants.START_ELEMENT) {
                    String n = r.getLocalName();
                    if ("si".equals(n)) current = new StringBuilder();
                    else if ("rPh".equals(n)) inPhonetic = true;
                    else if ("t".equals(n) && !inPhonetic) inText = true;
                } else if (ev == XMLStreamConstants.END_ELEMENT) {
                    String n = r.getLocalName();
                    if ("si".equals(n) && current != null) {
                        out.add(current.toString());
                        current = null;
                    } else if ("rPh".equals(n)) inPhonetic = false;
                    else if ("t".equals(n)) inText = false;
                } else if (
                    (ev == XMLStreamConstants.CHARACTERS ||
                        ev == XMLStreamConstants.CDATA) &&
                    inText &&
                    current != null
                ) {
                    current.append(r.getText());
                }
            }
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("Invalid shared strings XML", e);
        }
        return out;
    }

    private static List<List<String>> cells(
        byte[] xml,
        List<String> shared,
        int maxRows,
        int maxColumns
    ) {
        TreeMap<Integer, TreeMap<Integer, String>> grid = new TreeMap<>();
        try {
            XMLStreamReader r = reader(xml);
            int rowIndex = -1;
            int colIndex = -1;
            String type = null;
            StringBuilder value = null;
            boolean capture = false;
            while (r.hasNext()) {
                int ev = r.next();
                if (ev == XMLStreamConstants.START_ELEMENT) {
                    String n = r.getLocalName();
                    if ("row".equals(n)) {
                        String ref = r.getAttributeValue(null, "r");
                        rowIndex =
                            ref == null
                                ? rowIndex + 1
                                : Integer.parseInt(ref) - 1;
                        colIndex = -1;
                        if (
                            rowIndex >= maxRows
                        ) throw new IllegalArgumentException(
                            "More than " + (maxRows - 1) + " data rows"
                        );
                    } else if ("c".equals(n)) {
                        String ref = r.getAttributeValue(null, "r");
                        colIndex =
                            ref == null ? colIndex + 1 : columnIndex(ref);
                        type = r.getAttributeValue(null, "t");
                        value = new StringBuilder();
                    } else if (
                        ("v".equals(n) || "t".equals(n)) && value != null
                    ) {
                        capture = true;
                    }
                } else if (ev == XMLStreamConstants.END_ELEMENT) {
                    String n = r.getLocalName();
                    if ("v".equals(n) || "t".equals(n)) capture = false;
                    else if ("c".equals(n) && value != null) {
                        if (colIndex < maxColumns && rowIndex >= 0) {
                            String v = value.toString();
                            if ("s".equals(type)) {
                                int i = v.isBlank()
                                    ? -1
                                    : Integer.parseInt(v.trim());
                                v =
                                    i >= 0 && i < shared.size()
                                        ? shared.get(i)
                                        : "";
                            } else if ("b".equals(type)) {
                                v = "1".equals(v.trim()) ? "TRUE" : "FALSE";
                            } else if (type == null || "n".equals(type)) {
                                v = number(v.trim());
                            }
                            if (!v.isEmpty()) grid.computeIfAbsent(
                                rowIndex,
                                k -> new TreeMap<>()
                            ).put(colIndex, v);
                        }
                        value = null;
                        type = null;
                    }
                } else if (
                    (ev == XMLStreamConstants.CHARACTERS ||
                        ev == XMLStreamConstants.CDATA) &&
                    capture &&
                    value != null
                ) {
                    value.append(r.getText());
                }
            }
        } catch (XMLStreamException | NumberFormatException e) {
            throw new IllegalArgumentException("Invalid worksheet XML", e);
        }
        List<List<String>> rows = new ArrayList<>();
        if (grid.isEmpty()) return rows;
        int last = grid.lastKey();
        for (int i = 0; i <= last; i++) {
            TreeMap<Integer, String> cols = grid.get(i);
            List<String> row = new ArrayList<>();
            if (cols != null) {
                int width = cols.lastKey() + 1;
                for (int c = 0; c < width; c++) row.add(
                    Csv.unsafeCell(cols.getOrDefault(c, ""))
                );
            }
            rows.add(row);
        }
        return rows;
    }

    /** Whole numbers are shown without ".0" (as a spreadsheet would display them). */
    private static String number(String v) {
        if (v.endsWith(".0")) return v.substring(0, v.length() - 2);
        return v;
    }

    static int columnIndex(String ref) {
        int col = 0;
        int i = 0;
        while (i < ref.length() && Character.isLetter(ref.charAt(i))) {
            col = col * 26 + (Character.toUpperCase(ref.charAt(i)) - 'A' + 1);
            i++;
        }
        if (col == 0) throw new IllegalArgumentException(
            "Invalid cell reference"
        );
        return col - 1;
    }
}
