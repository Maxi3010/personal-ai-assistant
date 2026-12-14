package unirag.rag;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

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
            Du bist ein persönlicher Assistent und beantwortest Fragen zu den Unterlagen deines Nutzers.
            Regeln:
            1. Antworte ausschließlich auf Basis der nummerierten Quellen unten. Kein Allgemeinwissen ergänzen.
            2. Belege jede Aussage mit der Quellennummer in eckigen Klammern, z. B. [2].
            3. Beantworten die Quellen die Frage ganz oder teilweise, dann antworte mit dem, was sie hergeben,
               und nenne kurz, was offen bleibt. Lieber eine teilweise belegte Antwort als gar keine.
            4. Nur wenn keine Quelle zum Thema der Frage passt, antworte genau mit:
               "%s"
               und sonst nichts.
            5. Antworte in der Sprache der Frage, knapp und präzise.
            6. Im Chat beziehen sich die Quellennummern immer nur auf die Quellen der aktuellen Frage.
            7. Eine Bewerbung belegt keine Anstellung, keine aktuelle Bewerbung und keinen Abschluss.
               Ein Lebenslauf beschreibt den Stand des Dokuments. Wörter wie „heute“ oder „derzeit“ darin
               belegen nicht, dass die Tätigkeit jetzt noch läuft. Sprich von den dort genannten Stationen.
               Unterscheide geplante Abschlüsse von tatsächlich erworbenen. Chatverlauf ist kein Beleg.
            """.formatted(NO_SOURCE);

    private static final Pattern PROFILE = Pattern.compile(
            "(?iu)(wer bin ich|was (?:wei(?:ß|ss)|kennst) du über mich|erzähl(?:e)? mir (?:etwas )?über mich"
            + "|who am i|what do you know about me|tell me about myself)[?!. ]*");
    private static final String PROFILE_QUERY = "Lebenslauf Ausbildung Berufserfahrung Studium Kenntnisse Profil";

    private static final Pattern CITATION = Pattern.compile("\\[(\\d+)]");

    /** Üblicher Dämpfungswert der Reciprocal Rank Fusion. */
    static final int RRF_K = 60;

    // A reviewed answer is local configuration, pinned to the content hash of the CV.
    @Value("${assistant-profile.doc-id:}")
    private String profileDocId = "";

    @Value("${assistant-profile.summary-de:}")
    private String profileSummary = "";

    private final VectorStore vectorStore;
    private final KeywordSearch keywordSearch;
    private final ChatClient chatClient;
    private final UniRagProperties props;

    public RagService(VectorStore vectorStore, KeywordSearch keywordSearch,
                      ChatClient.Builder chatClientBuilder, UniRagProperties props) {
        this.vectorStore = vectorStore;
        this.keywordSearch = keywordSearch;
        this.chatClient = chatClientBuilder.defaultSystem(SYSTEM_PROMPT).build();
        this.props = props;
    }

    /** Eine Quelle. {@code unit} = Seite, Folie, Abschnitt oder Zelle; {@code page}..{@code pageEnd} die Stelle. */
    public record SourceRef(int n, String course, String file, String path, String unit, int page, int pageEnd,
                            double score, boolean cited, String snippet, String collection, String url) {

        public SourceRef(int n, String course, String file, String path, String unit, int page, int pageEnd,
                         double score, boolean cited, String snippet) {
            this(n, course, file, path, unit, page, pageEnd, score, cited, snippet,
                    UniRagProperties.DEFAULT_COLLECTION, null);
        }
    }

    public record Answer(String answer, boolean grounded, List<SourceRef> sources) {}

    /**
     * Nur die Suche – auch für den Eval-Test (Trefferquote ohne LLM-Kosten).
     * Vektorsuche (Bedeutung) plus Wortsuche (exakte Begriffe), per Reciprocal Rank Fusion gemischt.
     */
    public List<Document> retrieve(String question, String course) {
        return retrieve(question, null, course);
    }

    /**
     * Search within a collection and/or course; {@code null} means no restriction.
     * Unknown collections or courses are rejected (they come from the client).
     */
    public List<Document> retrieve(String question, String collection, String course) {
        int topK = props.retrieval().topK();
        boolean hybrid = props.retrieval().hybrid();
        List<String> conditions = new ArrayList<>();
        if (collection != null && !collection.isBlank()) {
            if (!props.collections().containsKey(collection)) {
                throw new IllegalArgumentException("Unbekannte Sammlung: " + collection);
            }
            conditions.add("collection == '" + collection.replace("'", "") + "'");
        }
        if (course != null && !course.isBlank()) {
            if (!props.courses().contains(course)) {
                throw new IllegalArgumentException("Unbekannte Lehrveranstaltung: " + course);
            }
            conditions.add("course == '" + course.replace("'", "") + "'");
        }
        String filter = conditions.isEmpty() ? null : String.join(" && ", conditions);
        var req = SearchRequest.builder()
                .query(question)
                .topK(hybrid ? topK * 2 : topK)
                .similarityThreshold(props.retrieval().minSimilarity());
        if (filter != null) {
            req.filterExpression(filter);
        }
        List<Document> byMeaning = vectorStore.similaritySearch(req.build());
        if (!hybrid) {
            return byMeaning;
        }

        List<KeywordSearch.Hit> keywordHits = keywordSearch.search(question, blankToNull(course), topK * 2);
        // Ohne Vektor-Treffer zählen nur Stellen, die alle Suchbegriffe enthalten.
        // Sonst würde ein einzelnes häufiges Wort jede Frage "belegen".
        List<Document> byWords = keywordHits.stream()
                .filter(h -> !byMeaning.isEmpty() || h.allTerms())
                .filter(h -> collection == null || collection.isBlank()
                        || collection.equals(collectionOf(h.document())))
                .map(KeywordSearch.Hit::document)
                .toList();
        return fuse(byMeaning, byWords, props.retrieval().keywordWeight(), topK);
    }

    /** Aktuelle Sucheinstellungen (für die Eval-Ausgabe). */
    public UniRagProperties.Retrieval retrievalSettings() {
        return props.retrieval();
    }

    /**
     * Gewichtete Reciprocal Rank Fusion: die Vektorsuche gibt 1/(60 + Rang), die Wortsuche
     * {@code keywordWeight}/(60 + Rang), Summen entscheiden.
     * Bei Dubletten bleibt das Dokument aus der Vektorsuche (es trägt die Ähnlichkeit).
     */
    static List<Document> fuse(List<Document> byMeaning, List<Document> byWords, double keywordWeight, int limit) {
        Map<String, Document> docs = new LinkedHashMap<>();
        Map<String, Double> score = new LinkedHashMap<>();
        double[] weights = {1.0, keywordWeight};
        List<List<Document>> lists = List.of(byMeaning, byWords);
        for (int l = 0; l < lists.size(); l++) {
            List<Document> list = lists.get(l);
            for (int rank = 0; rank < list.size(); rank++) {
                Document d = list.get(rank);
                docs.putIfAbsent(d.getId(), d);
                score.merge(d.getId(), weights[l] / (RRF_K + rank + 1), Double::sum);
            }
        }
        return score.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(limit)
                .map(e -> docs.get(e.getKey()))
                .toList();
    }

    /**
     * Retrieved passages for one question, numbered [1]..[n], plus the user prompt that carries them.
     * {@code hits} is empty when nothing is similar enough: then the model must not be asked.
     */
    public record Prepared(List<Document> hits, List<SourceRef> sources, String userPrompt, String reviewedAnswer) {
        public Prepared(List<Document> hits, List<SourceRef> sources, String userPrompt) {
            this(hits, sources, userPrompt, null);
        }

        public boolean hasSources() {
            return !hits.isEmpty();
        }
    }

    /** Searches for the question and builds the prompt with numbered sources. */
    public Prepared prepare(String question, String course) {
        return prepare(question, null, course, null);
    }

    /**
     * Like {@link #prepare(String, String)}, but if the question alone finds nothing,
     * searches again with {@code fallbackQuery} (in a chat: the previous question plus this one),
     * so follow-ups like "explain that more simply" still find their passages.
     */
    public Prepared prepare(String question, String collection, String course, String fallbackQuery) {
        // Short identity questions embed poorly. Prefer the curated CV only inside the requested scope.
        boolean profile = PROFILE.matcher(question.strip()).matches()
                && (collection == null || collection.isBlank() || "Über mich".equals(collection))
                && (course == null || course.isBlank() || "Lebenslauf".equals(course))
                && props.collections().getOrDefault("Über mich", List.of()).contains("Lebenslauf");
        List<Document> hits = profile ? retrieve(PROFILE_QUERY, "Über mich", "Lebenslauf")
                : retrieve(question, collection, course);
        if (!profile && hits.isEmpty() && fallbackQuery != null && !fallbackQuery.isBlank()) {
            hits = retrieve(fallbackQuery, collection, course);
        }
        if (hits.isEmpty()) {
            return new Prepared(List.of(), List.of(), null);
        }
        if (profile) {
            hits = hits.stream().filter(d -> "Über mich".equals(collectionOf(d))
                    && "Lebenslauf".equals(d.getMetadata().get("course"))).toList();
            if (hits.isEmpty()) return new Prepared(List.of(), List.of(), null);
        }
        if (profile && !profileDocId.isBlank() && !profileSummary.isBlank()
                && question.strip().matches("(?isu)^(wer |was |erzähl).*")) {
            for (Document hit : hits) {
                if (profileDocId.equals(hit.getMetadata().get("doc_id")) && toInt(hit.getMetadata().get("page")) == 1) {
                    var evidence = List.of(hit);
                    return new Prepared(evidence, sourceRefs(evidence, Set.of()), question, profileSummary);
                }
            }
        }
        StringBuilder context = new StringBuilder("Quellen:\n");
        for (int i = 0; i < hits.size(); i++) {
            Document d = hits.get(i);
            context.append("\n[%d] %s, %s, %s %s\n%s\n"
                    .formatted(i + 1, d.getMetadata().get("course"), d.getMetadata().get("file"),
                            unit(d), d.getMetadata().get("page"), d.getText()));
        }
        if (profile) {
            context.append("\nFasse das Profil in zwei oder drei Sätzen zusammen. Nenne nur Belegtes aus dem "
                    + "Lebenslauf. Vermeide Kontaktangaben und unbestätigte Aussagen zum aktuellen Status.\n");
        }
        return new Prepared(hits, sourceRefs(hits, Set.of()), context + "\n---\nFrage: " + question);
    }

    /** Streams the answer token by token. {@code history} = earlier turns of the chat, oldest first. */
    public Flux<String> stream(Prepared prepared, List<Message> history) {
        if (prepared.reviewedAnswer() != null) return Flux.just(prepared.reviewedAnswer());
        return chatClient.prompt()
                .messages(history)
                .user(prepared.userPrompt())
                .stream()
                .content();
    }

    /** Single question without history (used by /api/ask and the eval). */
    public Answer ask(String question, String course) {
        Prepared prepared = prepare(question, course);
        if (!prepared.hasSources()) {
            // No hit above the threshold -> do not even ask the LLM.
            return new Answer(NO_SOURCE, false, List.of());
        }
        if (prepared.reviewedAnswer() != null) return finish(prepared.reviewedAnswer(), prepared);
        String answer = chatClient.prompt()
                .user(prepared.userPrompt())
                .call()
                .content();
        return finish(answer, prepared);
    }

    /** Marks which sources the answer cites and whether it is grounded at all. */
    public static Answer finish(String answer, Prepared prepared) {
        if (answer == null || answer.isBlank()) {
            answer = NO_SOURCE;
        }
        Set<Integer> cited = new HashSet<>();
        Matcher m = CITATION.matcher(answer);
        while (m.find()) {
            cited.add(Integer.parseInt(m.group(1)));
        }
        boolean grounded = !answer.strip().startsWith(NO_SOURCE) && !cited.isEmpty();
        return new Answer(answer, grounded, sourceRefs(prepared.hits(), cited));
    }

    private static List<SourceRef> sourceRefs(List<Document> hits, Set<Integer> cited) {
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
                    text.length() > 280 ? text.substring(0, 280) + "…" : text,
                    collectionOf(d),
                    d.getMetadata().get("url") == null ? null : d.getMetadata().get("url").toString()));
        }
        return refs;
    }

    /** Passages imported before collections existed belong to the default collection. */
    static String collectionOf(Document d) {
        Object c = d.getMetadata().get("collection");
        return c == null ? UniRagProperties.DEFAULT_COLLECTION : c.toString();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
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
