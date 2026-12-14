package unirag;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import unirag.UniRagProperties.Source;
import unirag.ingest.SourceScanner;
import unirag.ingest.SourceScanner.SourceFile;

/** Fach-Zuordnung aus Ordnern, Ausschlüsse und PDF-Zwillinge. */
class SourceScannerTest {

    @TempDir Path base;

    private Path file(String rel) throws Exception {
        Path p = base.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, "Inhalt von " + rel);
        return p;
    }

    private UniRagProperties props() {
        return new UniRagProperties("", new UniRagProperties.Retrieval(6, 0.45), base.toString(), List.of(
                new Source("Bachelor Expose", "Bachelorarbeit", "6", false, List.of("Bachelor_Thesis_*.docx")),
                new Source(".", null, null, true, List.of("Bachelor Expose", "Internship", "Transcripts"))));
    }

    @Test
    void derivesSemesterAndCourseFromFolders() throws Exception {
        file("4. Semester/Data Mining/slides/L1.pdf");
        file("2.Semester/Operating_Systems/notes.md");
        file("Bachelor Expose/Bachelor_Thesis_X.pdf");

        List<SourceFile> files = SourceScanner.list(props(), new ArrayList<>());

        assertThat(files).extracting(f -> base.relativize(f.file()).toString().replace('\\', '/')
                        + "=" + f.course() + "/" + f.semester())
                .containsExactlyInAnyOrder(
                        "Bachelor Expose/Bachelor_Thesis_X.pdf=Bachelorarbeit/6",
                        "4. Semester/Data Mining/slides/L1.pdf=Data Mining/4",
                        "2.Semester/Operating_Systems/notes.md=Operating Systems/2");
        assertThat(props().courses()).startsWith("Bachelorarbeit").contains("Data Mining", "Operating Systems");
    }

    @Test
    void skipsExcludedFoldersToolInstallsAndUnsupportedFiles() throws Exception {
        file("Internship/Lebenslauf.pdf");
        file("Transcripts/Noten.pdf");
        file("Bachelor Expose/Bachelor_Thesis_X.docx");
        file("6. Semester/BA/eclipse-jee-2026/readme.txt");
        file("1.Semester/Web/node_modules/x/README.md");
        file("3. Semester/Stats/data.csv");
        Path ok = file("3. Semester/Stats/analysis.R");

        List<SourceFile> files = SourceScanner.list(props(), new ArrayList<>());

        assertThat(files).extracting(SourceFile::file).containsExactly(ok);
        assertThat(SourceScanner.isIncluded(props(), base.resolve("Transcripts/Noten.pdf"))).isFalse();
        assertThat(SourceScanner.isIncluded(props(), ok)).isTrue();
    }

    @Test
    void pptxNextToSameNamedPdfIsATwin() throws Exception {
        Path pptx = file("3. Semester/OS/L1.pptx");
        Path other = file("3. Semester/OS/L2.pptx");
        file("3. Semester/OS/L1.pdf");
        assertThat(SourceScanner.hasPdfTwin(pptx)).isTrue();
        assertThat(SourceScanner.hasPdfTwin(other)).isFalse();
    }

    @Test
    void collectionsGroupCourses() throws Exception {
        file("4. Semester/Data Mining/L1.pdf");
        file("Internship/cv.pdf");
        var props = new UniRagProperties("", new UniRagProperties.Retrieval(6, 0.45), base.toString(), List.of(
                new Source("Internship", "Bewerbungen", null, false, List.of(), "Über mich"),
                new Source(".", null, null, true, List.of("Internship"))));
        List<SourceFile> files = SourceScanner.list(props, new ArrayList<>());
        assertThat(files).extracting(SourceFile::collection).containsExactlyInAnyOrder("Über mich", "Studium");
        assertThat(SourceScanner.collections(props))
                .containsEntry("Über mich", List.of("Bewerbungen"))
                .containsEntry("Studium", List.of("Data Mining"));
    }
}
