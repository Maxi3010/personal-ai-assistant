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
import java.util.TreeMap;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import unirag.UniRagProperties;

/**
 * Liest die konfigurierten Unterlagen ein. Ein Chunk = eine zitierbare Stelle:
 * PDF-Seite, Folie (pptx), Abschnitt (docx, Text, Code) oder Zellen (ipynb).
 * Die Stelle ist gleichzeitig die Quellenangabe.
 */
@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);
    private static final int MIN_CHARS = 40;      // fast leere Seiten (Titelfolien, Bilder) überspringen
    private static final int BATCH = 64;

    private final VectorStore vectorStore;
    private final UniRagProperties props;
    private final GitHubImporter github;

    public IngestionService(VectorStore vectorStore, UniRagProperties props, GitHubImporter github) {
        this.vectorStore = vectorStore;
        this.props = props;
        this.github = github;
    }

    /**
     * Ergebnis eines Imports. {@code chunks} = zitierbare Stellen (Seiten, Folien, Abschnitte, Zellen).
     * {@code skippedPdfTwins} = pptx/docx, neben denen eine gleichnamige PDF liegt (nur die PDF wird importiert).
     */
    public record Report(int files, Map<String, Integer> filesByType, int chunks, int skippedDuplicates,
                         int skippedPdfTwins, int skippedEmptyChunks, List<String> errors, long seconds) {}

    public Report ingestAll() {
        return ingest(null);
    }

    /** Imports only the sources of one collection ({@code null} = everything). */
    public synchronized Report ingest(String collection) {
        long t0 = System.nanoTime();
        List<String> errors = new ArrayList<>();
        List<SourceScanner.SourceFile> all = SourceScanner.list(props, errors).stream()
                .filter(f -> collection == null || collection.equals(f.collection()))
                .toList();
        log.info("Import gestartet: {} Dateien gefunden", all.size());

        Set<String> seenHashes = new HashSet<>();
        Map<String, Integer> byType = new TreeMap<>();
        int files = 0, chunks = 0, dups = 0, twins = 0, empty = 0, i = 0;
        for (SourceScanner.SourceFile sf : all) {
            i++;
            Path file = sf.file();
            String rel = props.base().relativize(file).toString().replace('\\', '/');
            try {
                if (SourceScanner.hasPdfTwin(file)) {
                    twins++;
                    continue;
                }
                String hash = sha256(file);
                if (!seenHashes.add(hash)) {           // z. B. "clustering - Kopie.pdf"
                    log.info("[{}/{}] Duplikat übersprungen: {}", i, all.size(), rel);
                    dups++;
                    continue;
                }
                int[] counts = ingestFile(file, rel, hash, sf);
                chunks += counts[0];
                empty += counts[1];
                files++;
                byType.merge(DocumentExtractor.ext(file), 1, Integer::sum);
                log.info("[{}/{}] {} ({}): {} Stellen", i, all.size(), rel, sf.course(), counts[0]);
            } catch (Exception | LinkageError e) {
                log.warn("[{}/{}] Fehler bei {}: {}", i, all.size(), rel, e.toString());
                errors.add(rel + ": " + e.getMessage());
            }
        }
        for (UniRagProperties.Source s : props.sources()) {
            if (!s.isGitHub() || (collection != null && !collection.equals(s.collection()))) {
                continue;
            }
            try {
                GitHubImporter.Result r = github.importUser(s);
                chunks += r.chunks();
                byType.merge("github", r.repos(), Integer::sum);
                errors.addAll(r.errors());
            } catch (RuntimeException e) {
                log.warn("GitHub import for {} failed: {}", s.github(), e.toString());
                errors.add("GitHub " + s.github() + ": " + e.getMessage());
            }
        }
        long seconds = (System.nanoTime() - t0) / 1_000_000_000L;
        log.info("Import fertig in {} s: {} Dateien, {} Stellen, {} Fehler", seconds, files, chunks, errors.size());
        return new Report(files, byType, chunks, dups, twins, empty, errors, seconds);
    }

    /** @return {importierte Stellen, leere Stellen} */
    private int[] ingestFile(Path file, String relPath, String docId, SourceScanner.SourceFile sf) throws IOException {
        // Vorherige Version dieser Datei entfernen, damit Re-Import keine Dubletten erzeugt.
        vectorStore.delete("doc_id == '" + docId + "'");

        List<Document> docs = new ArrayList<>();
        int empty = 0;
        for (DocumentExtractor.Chunk c : DocumentExtractor.extract(file)) {
            String text = normalizeWhitespace(c.text());
            if (text.length() < MIN_CHARS) {
                empty++;
                continue;
            }
            Map<String, Object> meta = new HashMap<>();
            meta.put("doc_id", docId);
            meta.put("file", file.getFileName().toString());
            meta.put("path", relPath);
            meta.put("course", sf.course());
            meta.put("collection", sf.collection());
            meta.put("semester", sf.semester() == null ? "" : sf.semester());
            meta.put("unit", c.unit());
            meta.put("page", c.number());
            meta.put("page_end", c.numberEnd());
            String id = UUID.nameUUIDFromBytes((docId + "#" + c.unit() + "#" + c.number())
                    .getBytes(StandardCharsets.UTF_8)).toString();
            docs.add(Document.builder().id(id).text(text).metadata(meta).build());
        }
        for (int i = 0; i < docs.size(); i += BATCH) {
            vectorStore.add(docs.subList(i, Math.min(i + BATCH, docs.size())));
        }
        return new int[] {docs.size(), empty};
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
        return raw
                // Steuerzeichen (v. a. NUL aus manchen PDFs) lehnt PostgreSQL ab
                .replaceAll("[\\x00-\\x08\\x0E-\\x1F\\x7F\\uFFFE\\uFFFF]", "")
                .replace('\u00A0', ' ')
                .replaceAll("[ \\t\\x0B\\f]+", " ")
                .replaceAll(" ?\\r?\\n ?", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .strip();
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
