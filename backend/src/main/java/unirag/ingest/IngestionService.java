package unirag.ingest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.core.io.FileSystemResource;
import org.springframework.stereotype.Service;

import unirag.UniRagProperties;

/**
 * Liest die konfigurierten Unterlagen ein: eine PDF-Seite = ein Chunk.
 * Folien haben pro Seite wenig Text, darum ist "Seite" die natürliche Einheit
 * und liefert gleichzeitig eine exakte Quellenangabe.
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);
    private static final int MIN_CHARS = 40;      // fast leere Seiten (Titelfolien, Bilder) überspringen
    private static final int BATCH = 64;

    private final VectorStore vectorStore;
    private final UniRagProperties props;

    public IngestionService(VectorStore vectorStore, UniRagProperties props) {
        this.vectorStore = vectorStore;
        this.props = props;
    }

    public record Report(int files, int pages, int skippedDuplicates, int skippedEmptyPages, List<String> errors) {}

    public Report ingestAll() {
        Set<String> seenHashes = new HashSet<>();
        int files = 0, pages = 0, dups = 0, empty = 0;
        List<String> errors = new ArrayList<>();

        for (UniRagProperties.Source source : props.sources()) {
            Path root = props.base().resolve(source.path()).normalize();
            for (Path pdf : listPdfs(root, errors)) {
                try {
                    String hash = sha256(pdf);
                    if (!seenHashes.add(hash)) {           // z. B. "clustering - Kopie.pdf"
                        log.info("Duplikat übersprungen: {}", pdf);
                        dups++;
                        continue;
                    }
                    int[] counts = ingestPdf(pdf, hash, source);
                    pages += counts[0];
                    empty += counts[1];
                    files++;
                } catch (Exception e) {
                    log.warn("Fehler bei {}: {}", pdf, e.getMessage());
                    errors.add(props.base().relativize(pdf) + ": " + e.getMessage());
                }
            }
        }
        return new Report(files, pages, dups, empty, errors);
    }

    /** @return {importierte Seiten, leere Seiten} */
    private int[] ingestPdf(Path pdf, String docId, UniRagProperties.Source source) {
        // Vorherige Version dieser Datei entfernen, damit Re-Import keine Dubletten erzeugt.
        vectorStore.delete("doc_id == '" + docId + "'");

        var reader = new PagePdfDocumentReader(new FileSystemResource(pdf),
                PdfDocumentReaderConfig.builder().withPagesPerDocument(1).build());

        String relPath = props.base().relativize(pdf).toString().replace('\\', '/');
        List<Document> chunks = new ArrayList<>();
        int empty = 0;
        for (Document page : reader.get()) {
            String text = normalizeWhitespace(page.getText());
            if (text.length() < MIN_CHARS) {
                empty++;
                continue;
            }
            Object pageNo = page.getMetadata().getOrDefault(PagePdfDocumentReader.METADATA_START_PAGE_NUMBER, 0);
            Map<String, Object> meta = new HashMap<>();
            meta.put("doc_id", docId);
            meta.put("file", pdf.getFileName().toString());
            meta.put("path", relPath);
            meta.put("course", source.course());
            meta.put("semester", source.semester());
            meta.put("page", pageNo);
            String id = UUID.nameUUIDFromBytes((docId + "#" + pageNo).getBytes(StandardCharsets.UTF_8)).toString();
            chunks.add(Document.builder().id(id).text(text).metadata(meta).build());
        }
        for (int i = 0; i < chunks.size(); i += BATCH) {
            vectorStore.add(chunks.subList(i, Math.min(i + BATCH, chunks.size())));
        }
        log.info("{}: {} Seiten importiert ({} leer)", relPath, chunks.size(), empty);
        return new int[] {chunks.size(), empty};
    }

    /**
     * PDF-Text enthält oft lange Leerzeichenketten (Blocksatz, Spaltenlayout). Das kostet Tokens
     * und verwirrt kleine Modelle: Leerraum innerhalb einer Zeile auf ein Leerzeichen kürzen,
     * Zeilen trimmen, mehr als eine Leerzeile auf eine reduzieren.
     */
    public static String normalizeWhitespace(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\u00A0', ' ')
                .replaceAll("[ \\t\\x0B\\f]+", " ")
                .replaceAll(" ?\\r?\\n ?", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .strip();
    }

    private static List<Path> listPdfs(Path root, List<String> errors) {
        if (Files.isRegularFile(root)) {
            return List.of(root);
        }
        if (!Files.isDirectory(root)) {
            errors.add("Nicht gefunden: " + root);
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".pdf"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            errors.add(root + ": " + e.getMessage());
            return List.of();
        }
    }

    private static String sha256(Path file) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
