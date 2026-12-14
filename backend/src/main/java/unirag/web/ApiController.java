package unirag.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import unirag.UniRagProperties;
import unirag.ingest.IngestionService;
import unirag.ingest.SourceScanner;
import unirag.rag.RagService;

@RestController
@RequestMapping("/api")
public class ApiController {

    private final RagService rag;
    private final IngestionService ingestion;
    private final UniRagProperties props;

    public ApiController(RagService rag, IngestionService ingestion, UniRagProperties props) {
        this.rag = rag;
        this.ingestion = ingestion;
        this.props = props;
    }

    public record AskRequest(@NotBlank @Size(max = 2000) String question, String course) {}

    @PostMapping("/ask")
    public RagService.Answer ask(@Valid @RequestBody AskRequest req) {
        return rag.ask(req.question(), req.course());
    }

    @GetMapping("/courses")
    public List<String> courses() {
        return props.courses();
    }

    /** Collections with their courses, e.g. {"Studium": ["Data Mining", ...], "Über mich": [...]}. */
    @GetMapping("/collections")
    public Map<String, List<String>> collections() {
        return props.collections();
    }

    /** Import starten (dauert je nach Umfang einige Minuten). */
    @PostMapping("/ingest")
    public IngestionService.Report ingest(@RequestParam(required = false) String collection) {
        if (collection != null && !props.collections().containsKey(collection)) {
            throw new IllegalArgumentException("Unbekannte Sammlung: " + collection);
        }
        return ingestion.ingest(collection);
    }

    /**
     * Original-PDF ausliefern, damit man eine Quelle am Handy nachprüfen kann.
     * Nur Dateien innerhalb der konfigurierten Quellen sind erlaubt.
     */
    @GetMapping("/file")
    public ResponseEntity<Resource> file(@RequestParam String path) throws IOException {
        Path base = props.base();
        Path file = base.resolve(path).normalize();
        boolean allowed = file.startsWith(base)
                && file.getFileName().toString().toLowerCase().endsWith(".pdf")
                && SourceScanner.isIncluded(props, file)       // nur Quellen, keine ausgeschlossenen Ordner
                && Files.isRegularFile(file);
        if (!allowed) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header("Content-Disposition", "inline")
                .body(new FileSystemResource(file));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
}
