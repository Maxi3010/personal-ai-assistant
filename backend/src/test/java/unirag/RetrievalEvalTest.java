package unirag;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.yaml.snakeyaml.Yaml;

import unirag.rag.RagService;

/**
 * Prüft gegen die echte, bereits importierte Datenbank:
 *  1. Retrieval: liegt eine erwartete Seite unter den Top-k? (kostet keine LLM-Aufrufe)
 *  2. Antworten: zitiert die Antwort eine erwartete Seite? Sagt sie bei unbelegbaren Fragen "kein Beleg"?
 *
 * Läuft nur mit laufender DB + Ollama und nach POST /api/ingest:
 *   UNIRAG_EVAL=true mvnw test -Dtest=RetrievalEvalTest
 * Mit UNIRAG_EVAL_LLM=true werden zusätzlich die Antworten geprüft (kostet API-Aufrufe).
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "UNIRAG_EVAL", matches = "true")
class RetrievalEvalTest {

    @Autowired RagService rag;

    /**
     * Your own questions: UNIRAG_EVAL_QUESTIONS, else backend/config/eval-questions.yml (ignored by Git),
     * else the example in src/test/resources/eval.
     */
    @SuppressWarnings("unchecked")
    private Map<String, List<Map<String, Object>>> load() throws Exception {
        String env = System.getenv("UNIRAG_EVAL_QUESTIONS");
        java.nio.file.Path own = env != null && !env.isBlank()
                ? java.nio.file.Path.of(env) : java.nio.file.Path.of("config", "eval-questions.yml");
        if (java.nio.file.Files.isRegularFile(own)) {
            try (InputStream in = java.nio.file.Files.newInputStream(own)) {
                return new Yaml().load(in);
            }
        }
        try (InputStream in = getClass().getResourceAsStream("/eval/questions.example.yml")) {
            return new Yaml().load(in);
        }
    }

    private static boolean matches(String file, int page, Map<String, Object> q) {
        return file.equals(q.get("file")) && ((List<Integer>) q.get("pages")).contains(page);
    }

    @Test
    void retrievalHitRate() throws Exception {
        List<String> misses = new ArrayList<>();
        var qs = load().get("answerable");
        int first = 0;
        double reciprocalRanks = 0;
        for (var q : qs) {
            List<Document> hits = rag.retrieve((String) q.get("question"), null);
            int rank = 0;                                   // 1-basiert, 0 = nicht gefunden
            for (int i = 0; i < hits.size() && rank == 0; i++) {
                Document d = hits.get(i);
                if (matches(String.valueOf(d.getMetadata().get("file")),
                        ((Number) d.getMetadata().get("page")).intValue(), q)) {
                    rank = i + 1;
                }
            }
            if (rank == 1) first++;
            if (rank > 0) reciprocalRanks += 1.0 / rank;
            System.out.printf("%-28s %s  top: %s%n", q.get("id"), rank > 0 ? "PLATZ " + rank : "FEHLT  ",
                    hits.stream().limit(3).map(d -> d.getMetadata().get("file") + ":" + d.getMetadata().get("page")).toList());
            if (rank == 0) misses.add((String) q.get("id"));
        }
        double rate = 1.0 - (double) misses.size() / qs.size();
        var r = rag.retrievalSettings();
        System.out.printf("hybrid=%s keyword-weight=%.2f | Hit@k = %.0f %%  Hit@1 = %.0f %%  MRR = %.3f  (fehlend: %s)%n",
                r.hybrid(), r.keywordWeight(), rate * 100, 100.0 * first / qs.size(), reciprocalRanks / qs.size(), misses);
        assertThat(rate).as("Hit@k").isGreaterThanOrEqualTo(0.8);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UNIRAG_EVAL_LLM", matches = "true")
    void answersCiteSourcesAndRefuseWithoutEvidence() throws Exception {
        var data = load();
        for (var q : data.get("answerable")) {
            RagService.Answer a = rag.ask((String) q.get("question"), null);
            System.out.printf("%n[%s]%n%s%n", q.get("id"), a.answer());
            assertThat(a.grounded()).as(q.get("id") + " belegt").isTrue();
            assertThat(a.sources().stream().filter(RagService.SourceRef::cited)
                    .anyMatch(s -> matches(s.file(), s.page(), q)))
                    .as(q.get("id") + " zitiert erwartete Seite").isTrue();
        }
        for (var q : data.get("unanswerable")) {
            RagService.Answer a = rag.ask((String) q.get("question"), null);
            System.out.printf("%n[%s]%n%s%n", q.get("id"), a.answer());
            assertThat(a.grounded()).as(q.get("id") + " muss 'kein Beleg' liefern").isFalse();
        }
    }
}
