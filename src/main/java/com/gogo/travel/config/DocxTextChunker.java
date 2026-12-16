package com.gogo.travel.config;

import org.apache.poi.xwpf.usermodel.BodyElementType;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Application-owned DOCX text extraction and paragraph-aware chunking. */
public final class DocxTextChunker {

    private DocxTextChunker() {}

    public static List<String> read(InputStream input, int chunkSize) throws IOException {
        if (input == null || chunkSize < 1) {
            throw new IllegalArgumentException("Input and positive chunk size are required");
        }
        try (XWPFDocument doc = new XWPFDocument(input)) {
            List<String> chunks = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            for (IBodyElement element : doc.getBodyElements()) {
                String next = null;
                if (element.getElementType() == BodyElementType.PARAGRAPH) {
                    next = paragraphText((XWPFParagraph) element);
                } else if (element.getElementType() == BodyElementType.TABLE) {
                    next = tableText((XWPFTable) element);
                }
                if (next == null) continue;
                if (next.isBlank()) {
                    if (text.length() > 0) text.append('\n');
                    continue;
                }
                if (text.length() > 0) text.append("\n\n");
                text.append(next);
            }
            splitParagraphs(text.toString(), chunkSize, chunks);
            return chunks;
        }
    }

    private static void splitParagraphs(String source, int chunkSize, List<String> output) {
        StringBuilder chunk = new StringBuilder();
        for (String paragraph : source.split("\\n\\s*\\n")) {
            String part = paragraph.trim();
            if (part.isEmpty()) continue;
            if (chunk.length() > 0 && chunk.length() + part.length() + 2 > chunkSize) {
                output.add(chunk.toString());
                chunk.setLength(0);
            }
            if (chunk.length() > 0) chunk.append("\n\n");
            while (part.length() > chunkSize) {
                int room = chunkSize - chunk.length();
                if (room > 0) {
                    chunk.append(part, 0, room);
                    output.add(chunk.toString());
                    chunk.setLength(0);
                    part = part.substring(room);
                } else {
                    output.add(chunk.toString());
                    chunk.setLength(0);
                }
            }
            if (!part.isEmpty()) chunk.append(part);
        }
        if (chunk.length() > 0) output.add(chunk.toString());
    }

    private static String paragraphText(XWPFParagraph para) {
        String value = para.getText();
        if (value != null && !value.isEmpty()) return value.trim();
        StringBuilder fallback = new StringBuilder();
        for (XWPFRun run : para.getRuns()) {
            String runText = run.getText(0);
            if (runText != null) fallback.append(runText);
        }
        return fallback.toString().trim();
    }

    private static String tableText(XWPFTable table) {
        List<List<String>> rows = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            for (XWPFTableCell cell : row.getTableCells()) {
                cells.add(cell.getText().replace('\n', ' ').trim());
            }
            rows.add(cells);
        }
        if (rows.isEmpty()) return "";
        StringBuilder md = new StringBuilder("| ").append(String.join(" | ", rows.get(0))).append(" |\n| ");
        for (int i = 0; i < rows.get(0).size(); i++) {
            if (i > 0) md.append(" | ");
            md.append("---");
        }
        md.append(" |\n");
        for (int i = 1; i < rows.size(); i++) {
            md.append("| ").append(String.join(" | ", rows.get(i))).append(" |\n");
        }
        return md.toString().trim();
    }
}
