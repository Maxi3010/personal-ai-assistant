package unirag;

import java.nio.file.Path;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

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
     * beide Listen werden per Reciprocal Rank Fusion zusammengeführt. Fehlt der Wert, ist sie aus.
     * {@code keywordWeight}: Gewicht der Wortsuche in der Fusion (Vektorsuche = 1). Fehlt er, 1.
     */
    public record Retrieval(int topK, double minSimilarity, Boolean hybrid, Double keywordWeight) {

        @ConstructorBinding
        public Retrieval {
            hybrid = hybrid != null && hybrid;
            keywordWeight = keywordWeight == null ? 1.0 : keywordWeight;
        }

        public Retrieval(int topK, double minSimilarity) {
            this(topK, minSimilarity, null, null);
        }
    }

    /**
     * Eine Datei oder ein Ordner mit Unterlagen.
     * <ul>
     *   <li>Feste Lehrveranstaltung: {@code course} und {@code semester} angeben.</li>
     *   <li>{@code auto-course: true}: Semester = 1. Ordnerebene, Fach = 2. Ordnerebene
     *       (z. B. "4. Semester/Data Mining/..." -> Fach "Data Mining", Semester "4").</li>
     *   <li>{@code exclude}: Ordnernamen (beliebige Ebene) oder Dateinamen-Muster (Glob), die übersprungen werden.</li>
     *   <li>{@code collection}: collection the files belong to (e.g. "Studium", "Über mich"); default "Studium".</li>
     *   <li>{@code github}: instead of {@code path}, a GitHub user: imports the profile and the README of every
     *       own repository (no code). Course defaults to "GitHub". Optional token: {@code GITHUB_TOKEN}
     *       (then private repositories are included too).</li>
     * </ul>
     */
    public record Source(String path, String course, String semester, boolean autoCourse, List<String> exclude,
                         String collection, String github) {

        @ConstructorBinding
        public Source {
            exclude = exclude == null ? List.of() : List.copyOf(exclude);
            collection = collection == null || collection.isBlank() ? DEFAULT_COLLECTION : collection.strip();
            if (github != null && !github.isBlank() && (course == null || course.isBlank())) {
                course = "GitHub";
            }
        }

        /** Source in the default collection. */
        public Source(String path, String course, String semester, boolean autoCourse, List<String> exclude) {
            this(path, course, semester, autoCourse, exclude, null, null);
        }

        public Source(String path, String course, String semester, boolean autoCourse, List<String> exclude,
                      String collection) {
            this(path, course, semester, autoCourse, exclude, collection, null);
        }

        /** A GitHub user whose profile and repository READMEs are imported instead of a folder. */
        public boolean isGitHub() {
            return github != null && !github.isBlank();
        }
    }

    /** Collection of sources that do not name one (the degree, imported before collections existed). */
    public static final String DEFAULT_COLLECTION = "Studium";

    public Path base() {
        return Path.of(baseDir).toAbsolutePath().normalize();
    }

    /** Alle Lehrveranstaltungen (feste plus automatisch aus den Ordnern abgeleitete). */
    public List<String> courses() {
        return SourceScanner.courses(this);
    }

    /** Collections with their courses, in config order. */
    public java.util.Map<String, List<String>> collections() {
        return SourceScanner.collections(this);
    }
}
