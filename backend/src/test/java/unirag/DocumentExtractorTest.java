package unirag;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import unirag.ingest.DocumentExtractor;
import unirag.ingest.DocumentExtractor.Chunk;

/** Zerlegung der neuen Formate in zitierbare Stellen. */
class DocumentExtractorTest {

    @TempDir Path dir;

    @Test
    void pptxGivesOneChunkPerSlide() throws Exception {
        Path f = dir.resolve("os.pptx");
        try (XMLSlideShow show = new XMLSlideShow(); OutputStream out = Files.newOutputStream(f)) {
            for (String text : List.of("Prozesse und Threads", "Scheduling: Round Robin")) {
                XSLFTextBox box = show.createSlide().createTextBox();
                box.setText(text);
            }
            show.write(out);
        }
        List<Chunk> chunks = DocumentExtractor.extract(f);
        assertThat(chunks).extracting(Chunk::unit, Chunk::number)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("Folie", 1), org.assertj.core.groups.Tuple.tuple("Folie", 2));
        assertThat(chunks.get(1).text()).contains("Round Robin");
    }

    @Test
    void docxIsSplitIntoSections() throws Exception {
        Path f = dir.resolve("db.docx");
        try (XWPFDocument doc = new XWPFDocument(); OutputStream out = Files.newOutputStream(f)) {
            for (int i = 0; i < 40; i++) {
                doc.createParagraph().createRun().setText("Absatz " + i + ": Die dritte Normalform verlangt, dass kein Nichtschlüsselattribut transitiv abhängt.");
            }
            doc.write(out);
        }
        List<Chunk> chunks = DocumentExtractor.extract(f);
        assertThat(chunks).hasSizeGreaterThan(1).allSatisfy(c -> {
            assertThat(c.unit()).isEqualTo("Abschnitt");
            assertThat(c.text().length()).isLessThanOrEqualTo(DocumentExtractor.SECTION_CHARS + 1);
        });
        assertThat(chunks).extracting(Chunk::number).startsWith(1, 2);
    }

    @Test
    void notebookCellsAreGroupedWithCellNumbers() throws Exception {
        Path f = dir.resolve("ml.ipynb");
        Files.writeString(f, """
                {"cells": [
                  {"cell_type": "markdown", "source": ["# k-Means\\n", "Clustering mit k Zentren"]},
                  {"cell_type": "code", "source": []},
                  {"cell_type": "code", "source": "from sklearn.cluster import KMeans"}
                ]}
                """);
        List<Chunk> chunks = DocumentExtractor.extract(f);
        assertThat(chunks).singleElement().satisfies(c -> {
            assertThat(c.unit()).isEqualTo("Zelle");
            assertThat(c.number()).isEqualTo(1);
            assertThat(c.numberEnd()).isEqualTo(3);
            assertThat(c.text()).contains("k-Means", "```\nfrom sklearn.cluster import KMeans\n```");
        });
    }

    @Test
    void textFallsBackToLatin1() throws Exception {
        Path f = dir.resolve("notes.R");
        Files.write(f, "# Größe der Stichprobe\nx <- 1".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        assertThat(DocumentExtractor.extract(f)).singleElement()
                .satisfies(c -> assertThat(c.text()).contains("Größe der Stichprobe"));
    }
}
