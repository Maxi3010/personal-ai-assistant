package unirag;

import java.nio.file.Path;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Alles unter "unirag:" in application.yml. */
@ConfigurationProperties("unirag")
public record UniRagProperties(
        String accessToken,
        Retrieval retrieval,
        String baseDir,
        List<Source> sources) {

    public record Retrieval(int topK, double minSimilarity) {}

    /** Eine Datei oder ein Ordner mit Unterlagen einer Lehrveranstaltung. */
    public record Source(String path, String course, String semester) {}

    public Path base() {
        return Path.of(baseDir).toAbsolutePath().normalize();
    }

    public List<String> courses() {
        return sources.stream().map(Source::course).distinct().toList();
    }
}
