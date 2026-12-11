package unirag.rag;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import unirag.UniRagProperties;

/**
 * Retrieval + Generierung. Die Suche machen wir bewusst selbst (statt eines fertigen
 * Advisors), damit wir volle Kontrolle über Quellen-Nummerierung und die
 * "kein Beleg"-Regel haben.
 */
@Service
public class RagService {

    public static final String NO_SOURCE =
            "In deinen Unterlagen habe ich dazu keinen ausreichenden Beleg gefunden.";

    private static final String SYSTEM_PROMPT = """
            Du bist ein Lernassistent für die Studienunterlagen von Maximilian.
            Regeln:
            1. Antworte ausschließlich auf Basis der nummerierten Quellen unten. Kein Allgemeinwissen ergänzen.
            2. Belege jede Aussage mit der Quellennummer in eckigen Klammern, z. B. [2].
            3. Beantworten die Quellen die Frage ganz oder teilweise, dann antworte mit dem, was sie hergeben,
               und nenne kurz, was offen bleibt. Lieber eine teilweise belegte Antwort als gar keine.
            4. Nur wenn keine Quelle zum Thema der Frage passt, antworte genau mit:
               "%s"
               und sonst nichts.
            5. Antworte in der Sprache der Frage, knapp und präzise.
            """.formatted(NO_SOURCE);

    private static final Pattern CITATION = Pattern.compile("\\[(\\d+)]");

    private final VectorStore vectorStore;
    private final ChatClient chatClient;
    private final UniRagProperties props;

    public RagService(VectorStore vectorStore, ChatClient.Builder chatClientBuilder, UniRagProperties props) {
        this.vectorStore = vectorStore;
        this.chatClient = chatClientBuilder.defaultSystem(SYSTEM_PROMPT).build();
        this.props = props;
    }

    /** Eine Quelle. {@code unit} = Seite, Folie, Abschnitt oder Zelle; {@code page}..{@code pageEnd} die Stelle. */
    public record SourceRef(int n, String course, String file, String path, String unit, int page, int pageEnd,
                            double score, boolean cited, String snippet) {}

    public record Answer(String answer, boolean grounded, List<SourceRef> sources) {}

    /** Nur die Suche – für den Eval-Test (Trefferquote ohne LLM-Kosten). */
    public List<Document> retrieve(String question, String course) {
        var req = SearchRequest.builder()
                .query(question)
                .topK(props.retrieval().topK())
                .similarityThreshold(props.retrieval().minSimilarity());
        if (course != null && !course.isBlank()) {
            if (!props.courses().contains(course)) {
                throw new IllegalArgumentException("Unbekannte Lehrveranstaltung: " + course);
            }
            req.filterExpression("course == '" + course.replace("'", "") + "'");
        }
        return vectorStore.similaritySearch(req.build());
    }

    public Answer ask(String question, String course) {
        List<Document> hits = retrieve(question, course);
        if (hits.isEmpty()) {
            // Kein Treffer über der Schwelle -> gar nicht erst das LLM fragen.
            return new Answer(NO_SOURCE, false, List.of());
        }

        StringBuilder context = new StringBuilder("Quellen:\n");
        for (int i = 0; i < hits.size(); i++) {
            Document d = hits.get(i);
            context.append("\n[%d] %s, %s, %s %s\n%s\n"
                    .formatted(i + 1, d.getMetadata().get("course"), d.getMetadata().get("file"),
                            unit(d), d.getMetadata().get("page"), d.getText()));
        }

        String answer = chatClient.prompt()
                .user(context + "\n---\nFrage: " + question)
                .call()
                .content();
        if (answer == null) {
            answer = NO_SOURCE;
        }

        Set<Integer> cited = new HashSet<>();
        Matcher m = CITATION.matcher(answer);
        while (m.find()) {
            cited.add(Integer.parseInt(m.group(1)));
        }
        boolean grounded = !answer.strip().startsWith(NO_SOURCE) && !cited.isEmpty();

        List<SourceRef> refs = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            Document d = hits.get(i);
            String text = d.getText() == null ? "" : d.getText();
            refs.add(new SourceRef(i + 1,
                    String.valueOf(d.getMetadata().get("course")),
                    String.valueOf(d.getMetadata().get("file")),
                    String.valueOf(d.getMetadata().get("path")),
                    unit(d),
                    toInt(d.getMetadata().get("page")),
                    toInt(d.getMetadata().getOrDefault("page_end", d.getMetadata().get("page"))),
                    d.getScore() == null ? 0 : d.getScore(),
                    cited.contains(i + 1),
                    text.length() > 280 ? text.substring(0, 280) + "…" : text));
        }
        return new Answer(answer, grounded, refs);
    }

    private static String unit(Document d) {
        Object u = d.getMetadata().get("unit");
        return u == null ? "Seite" : u.toString();          // ältere Importe: nur PDF-Seiten
    }

    private static int toInt(Object o) {
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (NumberFormatException e) { return 0; }
    }
}
