package unirag.ingest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import unirag.UniRagProperties;
import unirag.UniRagProperties.Source;

/**
 * Findet die zu importierenden Dateien und ordnet sie einer Lehrveranstaltung zu.
 * Werkzeug-Installationen und Build-Ordner (Eclipse, node_modules, target, ...) werden übersprungen.
 */
public final class SourceScanner {

    public record SourceFile(Path file, String course, String semester, String collection) {

        public SourceFile(Path file, String course, String semester) {
            this(file, course, semester, UniRagProperties.DEFAULT_COLLECTION);
        }
    }

    private static final Set<String> SKIP_DIRS = Set.of(
            "node_modules", "target", "bin", "build", "out", "venv", "__pycache__", "site-packages");
    private static final Pattern DIGITS = Pattern.compile("\\d+");

    /** Zwischenspeicher für die Fächerliste (das Durchsuchen der Ordner kostet etwas). */
    private static volatile List<String> cachedCourses;
    private static volatile Map<String, List<String>> cachedCollections;

    private SourceScanner() {}

    public static List<SourceFile> list(UniRagProperties props, List<String> errors) {
        Map<Path, SourceFile> out = new LinkedHashMap<>();   // erste passende Quelle gewinnt
        for (Source s : props.sources()) {
            if (s.isGitHub()) {
                continue;                                   // imported by GitHubImporter
            }
            Path root = props.base().resolve(s.path()).normalize();
            if (Files.isRegularFile(root)) {
                out.putIfAbsent(root, new SourceFile(root, s.course(), s.semester(), s.collection()));
                continue;
            }
            if (!Files.isDirectory(root)) {
                errors.add("Nicht gefunden: " + root);
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(Files::isRegularFile)
                        .filter(DocumentExtractor::isSupported)
                        .filter(p -> !excluded(root, p, s))
                        .sorted()
                        .forEach(p -> out.putIfAbsent(p, describe(root, p, s)));
            } catch (IOException | UncheckedIOException e) {
                errors.add(root + ": " + e.getMessage());
            }
        }
        List<SourceFile> files = new ArrayList<>(out.values());
        cachedCourses = coursesOf(props, files);
        cachedCollections = collectionsOf(props, files);
        return files;
    }

    /** Liegt die Datei in einer Quelle und ist nicht ausgeschlossen? (Schutz für /api/file) */
    public static boolean isIncluded(UniRagProperties props, Path file) {
        Path f = file.toAbsolutePath().normalize();
        for (Source s : props.sources()) {
            if (s.isGitHub()) {
                continue;
            }
            Path root = props.base().resolve(s.path()).normalize();
            if (f.equals(root)) {
                return true;
            }
            if (f.startsWith(root) && !excluded(root, f, s)) {
                return true;
            }
        }
        return false;
    }

    public static List<String> courses(UniRagProperties props) {
        boolean anyAuto = props.sources().stream().anyMatch(Source::autoCourse);
        if (!anyAuto) {
            return props.sources().stream().map(Source::course).distinct().toList();
        }
        List<String> c = cachedCourses;
        if (c == null) {
            list(props, new ArrayList<>());
            c = cachedCourses;
        }
        return c;
    }

    /** Collections in config order, each with its courses. */
    public static Map<String, List<String>> collections(UniRagProperties props) {
        Map<String, List<String>> c = cachedCollections;
        if (c == null) {
            list(props, new ArrayList<>());
            c = cachedCollections;
        }
        return c;
    }

    /** Gibt es neben einer pptx/docx eine gleichnamige PDF? Dann nur die PDF importieren (Seiten zitierbar). */
    public static boolean hasPdfTwin(Path file) {
        String ext = DocumentExtractor.ext(file);
        if (!ext.equals("pptx") && !ext.equals("docx")) {
            return false;
        }
        String name = file.getFileName().toString();
        String stem = name.substring(0, name.lastIndexOf('.'));
        Path dir = file.getParent();
        return dir != null && (Files.exists(dir.resolve(stem + ".pdf")) || Files.exists(dir.resolve(stem + ".PDF")));
    }

    static boolean excluded(Path root, Path file, Source s) {
        Path rel = root.relativize(file);
        int n = rel.getNameCount();
        for (int i = 0; i < n - 1; i++) {
            String dir = rel.getName(i).toString();
            if (skipDir(dir) || s.exclude().stream().anyMatch(dir::equalsIgnoreCase)) {
                return true;
            }
        }
        Path name = rel.getFileName();
        for (String e : s.exclude()) {
            if (name != null && FileSystems.getDefault().getPathMatcher("glob:" + e).matches(name)) {
                return true;
            }
        }
        return false;
    }

    static boolean skipDir(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.startsWith(".") || n.startsWith("eclipse-") || SKIP_DIRS.contains(n);
    }

    static SourceFile describe(Path root, Path file, Source s) {
        if (!s.autoCourse()) {
            return new SourceFile(file, s.course(), s.semester(), s.collection());
        }
        Path rel = root.relativize(file);
        int dirs = rel.getNameCount() - 1;
        if (dirs == 0) {
            return new SourceFile(file, s.course() != null ? s.course() : "Allgemein", s.semester(), s.collection());
        }
        String top = rel.getName(0).toString();
        Matcher m = DIGITS.matcher(top);
        String semester = m.find() ? m.group() : "";
        String course = dirs >= 2 ? pretty(rel.getName(1).toString()) : pretty(top);
        return new SourceFile(file, course, semester, s.collection());
    }

    static String pretty(String folder) {
        return folder.replace('_', ' ').replaceAll("\\s+", " ").strip();
    }

    private static Map<String, List<String>> collectionsOf(UniRagProperties props, List<SourceFile> files) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        props.sources().forEach(s -> out.computeIfAbsent(s.collection(), k -> new LinkedHashSet<>()));
        props.sources().stream().filter(s -> !s.autoCourse() && s.course() != null)
                .forEach(s -> out.get(s.collection()).add(s.course()));
        files.stream().sorted((a, b) -> String.CASE_INSENSITIVE_ORDER.compare(a.course(), b.course()))
                .forEach(f -> out.computeIfAbsent(f.collection(), k -> new LinkedHashSet<>()).add(f.course()));
        Map<String, List<String>> result = new LinkedHashMap<>();
        out.forEach((k, v) -> result.put(k, List.copyOf(v)));
        return java.util.Collections.unmodifiableMap(result);
    }

    private static List<String> coursesOf(UniRagProperties props, List<SourceFile> files) {
        Set<String> courses = new LinkedHashSet<>();
        props.sources().stream().filter(s -> !s.autoCourse()).map(Source::course).forEach(courses::add);
        files.stream().map(SourceFile::course).sorted(String.CASE_INSENSITIVE_ORDER).forEach(courses::add);
        return List.copyOf(courses);
    }
}
