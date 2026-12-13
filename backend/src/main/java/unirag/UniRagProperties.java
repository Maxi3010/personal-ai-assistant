package unirag;

import java.nio.file.Path;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

import unirag.ingest.SourceScanner;

/** Alles unter "unirag:" in application.yml. */
@ConfigurationProperties("unirag")
public record UniRagProperties(
        String accessToken,
        Retrieval retrieval,
        String baseDir,
        List<Source> sources) {

    /**
     * Suche. {@code hybrid}: zusätzlich zur Vektorsuche eine Wortsuche (Postgres-Volltext),
     * beide Listen werden per Reciprocal Rank Fusion zusammengeführt. Fehlt der Wert, ist sie an.
     */
    public record Retrieval(int topK, double minSimilarity, Boolean hybrid) {

        public Retrieval {
            hybrid = hybrid == null || hybrid;
        }
    }

    /**
     * Eine Datei oder ein Ordner mit Unterlagen.
     * <ul>
     *   <li>Feste Lehrveranstaltung: {@code course} und {@code semester} angeben.</li>
     *   <li>{@code auto-course: true}: Semester = 1. Ordnerebene, Fach = 2. Ordnerebene
     *       (z. B. "4. Semester/Data Mining/..." -> Fach "Data Mining", Semester "4").</li>
     *   <li>{@code exclude}: Ordnernamen (beliebige Ebene) oder Dateinamen-Muster (Glob), die übersprungen werden.</li>
     * </ul>
     */
    public record Source(String path, String course, String semester, boolean autoCourse, List<String> exclude) {

        public Source {
            exclude = exclude == null ? List.of() : List.copyOf(exclude);
        }
    }

    public Path base() {
        return Path.of(baseDir).toAbsolutePath().normalize();
    }

    /** Alle Lehrveranstaltungen (feste plus automatisch aus den Ordnern abgeleitete). */
    public List<String> courses() {
        return SourceScanner.courses(this);
    }
}
