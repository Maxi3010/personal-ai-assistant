package unirag.ingest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFNotes;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.core.io.FileSystemResource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Zerlegt eine Datei in zitierbare Stellen:
 * PDF -> Seite, pptx -> Folie, docx/Text/Code -> Abschnitt (~1500 Zeichen), ipynb -> Zellen.
 */
public final class DocumentExtractor {

    /** Eine zitierbare Stelle. {@code number}..{@code numberEnd} z. B. Seite 3 oder Zellen 4–9. */
    public record Chunk(String unit, int number, int numberEnd, String text) {}

    public static final int SECTION_CHARS = 1500;

    public static final Set<String> TEXT_EXT =
            Set.of("txt", "md", "r", "rmd", "py", "java", "sql", "c", "h", "tex");
    public static final Set<String> SUPPORTED;

    static {
        var s = new java.util.HashSet<>(TEXT_EXT);
        s.addAll(Set.of("pdf", "pptx", "docx", "ipynb"));
        SUPPORTED = Set.copyOf(s);
        // Folien mit großen, stark komprimierbaren Bildern lösen sonst POIs Zip-Bomb-Schutz aus.
        // Es sind nur eigene, lokale Dateien; die Grenze daher lockern statt die Datei zu verlieren.
        ZipSecureFile.setMinInflateRatio(0.001);
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private DocumentExtractor() {}

    public static String ext(Path p) {
        String n = p.getFileName().toString();
        int dot = n.lastIndexOf('.');
        return dot < 0 ? "" : n.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static boolean isSupported(Path p) {
        return SUPPORTED.contains(ext(p));
    }

    public static List<Chunk> extract(Path file) throws IOException {
        return switch (ext(file)) {
            case "pdf" -> pdf(file);
            case "pptx" -> pptx(file);
            case "docx" -> docx(file);
            case "ipynb" -> ipynb(file);
            default -> sections(readText(file), "Abschnitt");
        };
    }

    // ---------- PDF ----------

    static List<Chunk> pdf(Path file) throws IOException {
        try {
            var reader = new PagePdfDocumentReader(new FileSystemResource(file),
                    PdfDocumentReaderConfig.builder().withPagesPerDocument(1).build());
            List<Chunk> out = new ArrayList<>();
            for (Document page : reader.get()) {
                Object no = page.getMetadata().getOrDefault(PagePdfDocumentReader.METADATA_START_PAGE_NUMBER, 0);
                int n = no instanceof Number num ? num.intValue() : Integer.parseInt(String.valueOf(no));
                out.add(new Chunk("Seite", n, n, page.getText()));
            }
            return out;
        } catch (RuntimeException e) {
            // z. B. "Unreasonable number of lines" beim Layout-Leser: einfacher Text-Export als Rückfall
            return pdfPlain(file);
        }
    }

    static List<Chunk> pdfPlain(Path file) throws IOException {
        List<Chunk> out = new ArrayList<>();
        try (PDDocument doc = Loader.loadPDF(file.toFile())) {
            PDFTextStripper stripper = new PDFTextStripper();
            for (int i = 1; i <= doc.getNumberOfPages(); i++) {
                stripper.setStartPage(i);
                stripper.setEndPage(i);
                out.add(new Chunk("Seite", i, i, stripper.getText(doc)));
            }
        }
        return out;
    }

    // ---------- PowerPoint ----------

    static List<Chunk> pptx(Path file) throws IOException {
        List<Chunk> out = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file); XMLSlideShow show = new XMLSlideShow(in)) {
            int n = 0;
            for (XSLFSlide slide : show.getSlides()) {
                n++;
                StringBuilder sb = new StringBuilder();
                for (XSLFShape shape : slide.getShapes()) {
                    appendShape(shape, sb);
                }
                XSLFNotes notes = slide.getNotes();
                if (notes != null) {
                    StringBuilder nb = new StringBuilder();
                    for (List<XSLFTextParagraph> paras : notes.getTextParagraphs()) {
                        for (XSLFTextParagraph p : paras) {
                            nb.append(p.getText()).append('\n');
                        }
                    }
                    if (!nb.toString().isBlank()) {
                        sb.append("\nNotizen:\n").append(nb);
                    }
                }
                out.add(new Chunk("Folie", n, n, sb.toString()));
            }
        }
        return out;
    }

    private static void appendShape(XSLFShape shape, StringBuilder sb) {
        if (shape instanceof XSLFTextShape t) {
            sb.append(t.getText()).append('\n');
        } else if (shape instanceof XSLFTable table) {
            for (XSLFTableRow row : table.getRows()) {
                List<String> cells = new ArrayList<>();
                for (XSLFTableCell cell : row.getCells()) {
                    cells.add(cell.getText());
                }
                sb.append(String.join(" | ", cells)).append('\n');
            }
        } else if (shape instanceof XSLFGroupShape group) {
            for (XSLFShape child : group.getShapes()) {
                appendShape(child, sb);
            }
        }
    }

    // ---------- Word ----------

    static List<Chunk> docx(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file);
             XWPFDocument doc = new XWPFDocument(in);
             XWPFWordExtractor ex = new XWPFWordExtractor(doc)) {
            return sections(ex.getText(), "Abschnitt");
        }
    }

    // ---------- Jupyter ----------

    static List<Chunk> ipynb(Path file) throws IOException {
        JsonNode cells = JSON.readTree(readText(file)).path("cells");
        List<Chunk> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        int idx = 0, start = -1, last = -1;
        for (JsonNode cell : cells) {
            idx++;
            String src = joinSource(cell.path("source"));
            if (src.isBlank()) {
                continue;
            }
            boolean code = "code".equals(cell.path("cell_type").asString(""));
            String piece = code ? "```\n" + src.strip() + "\n```" : src.strip();
            if (sb.length() > 0 && sb.length() + piece.length() > SECTION_CHARS) {
                out.add(new Chunk("Zelle", start, last, sb.toString()));
                sb.setLength(0);
                start = -1;
            }
            if (start < 0) {
                start = idx;
            }
            sb.append(piece).append("\n\n");
            last = idx;
        }
        if (sb.length() > 0) {
            out.add(new Chunk("Zelle", start, last, sb.toString()));
        }
        return out;
    }

    private static String joinSource(JsonNode source) {
        if (source.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode line : source) {
                sb.append(line.asString(""));
            }
            return sb.toString();
        }
        return source.asString("");
    }

    // ---------- Text / Code ----------

    static String readText(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, StandardCharsets.ISO_8859_1);   // ältere Windows-Dateien
        }
    }

    /** Teilt Text an Zeilengrenzen in Abschnitte von höchstens ~{@link #SECTION_CHARS} Zeichen. */
    static List<Chunk> sections(String text, String unit) {
        List<Chunk> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\\R", -1)) {
            while (line.length() > SECTION_CHARS) {             // sehr lange Zeile hart teilen
                if (sb.length() > 0) {
                    out.add(chunk(unit, out.size() + 1, sb));
                }
                sb.append(line, 0, SECTION_CHARS);
                out.add(chunk(unit, out.size() + 1, sb));
                line = line.substring(SECTION_CHARS);
            }
            if (sb.length() > 0 && sb.length() + line.length() + 1 > SECTION_CHARS) {
                out.add(chunk(unit, out.size() + 1, sb));
            }
            sb.append(line).append('\n');
        }
        if (!sb.toString().isBlank()) {
            out.add(chunk(unit, out.size() + 1, sb));
        }
        return out;
    }

    private static Chunk chunk(String unit, int n, StringBuilder sb) {
        Chunk c = new Chunk(unit, n, n, sb.toString());
        sb.setLength(0);
        return c;
    }
}
