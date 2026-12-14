package unirag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import unirag.rag.KeywordSearch;
import unirag.rag.RagService;

/** Schnelle Tests ohne DB/LLM: Quellenlogik und "kein Beleg"-Pfad. */
class RagServiceTest {

    VectorStore store = mock(VectorStore.class);
    KeywordSearch keywords = mock(KeywordSearch.class);
    ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
    RagService rag;

    @BeforeEach
    void setUp() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultSystem(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(client);
        rag = new RagService(store, keywords, builder, props(true, 1.0));
    }

    private static UniRagProperties props(boolean hybrid, double keywordWeight) {
        return new UniRagProperties("", new UniRagProperties.Retrieval(6, 0.45, hybrid, keywordWeight), "/tmp",
                List.of(new UniRagProperties.Source("x", "Machine Learning", "4", false, List.of()),
                        new UniRagProperties.Source("y", "Bewerbungen", null, false, List.of(), "Über mich"),
                        new UniRagProperties.Source("cv", "Lebenslauf", null, false, List.of(), "Über mich")));
    }

    private static Document page(String file, int page, double score) {
        return Document.builder().id(file + "#" + page).text("Inhalt " + file + " " + page).score(score)
                .metadata(Map.of("file", file, "page", page, "course", "Machine Learning", "path", "x/" + file))
                .build();
    }

    @Test
    void noHitsMeansNoLlmCallAndNoSourceAnswer() {
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        var a = rag.ask("Was sagt meine Thesis zu Blockchain?", null);
        assertThat(a.grounded()).isFalse();
        assertThat(a.answer()).isEqualTo(RagService.NO_SOURCE);
        verify(client, never()).prompt();
    }

    @Test
    void citedSourcesAreMarked() {
        when(store.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(page("A.pdf", 3, 0.8), page("B.pdf", 7, 0.6)));
        when(client.prompt().user(anyString()).call().content()).thenReturn("Random Forest nutzt Bagging [2].");
        var a = rag.ask("Was ist Random Forest?", null);
        assertThat(a.grounded()).isTrue();
        assertThat(a.sources()).extracting(RagService.SourceRef::cited).containsExactly(false, true);
        assertThat(a.sources().get(1).page()).isEqualTo(7);
    }

    @Test
    void llmRefusalIsNotGrounded() {
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(page("A.pdf", 1, 0.5)));
        when(client.prompt().user(anyString()).call().content()).thenReturn(RagService.NO_SOURCE);
        assertThat(rag.ask("Raft?", null).grounded()).isFalse();
    }

    @Test
    void unknownCourseIsRejected() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> rag.retrieve("x", "Hacking"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static KeywordSearch.Hit word(String file, int page, boolean allTerms) {
        return new KeywordSearch.Hit(Document.builder().id(file + "#" + page).text("Inhalt")
                .metadata(Map.of("file", file, "page", page, "course", "Machine Learning", "path", "x/" + file))
                .build(), allTerms);
    }

    private static List<String> ids(List<Document> docs) {
        return docs.stream().map(Document::getId).toList();
    }

    @Test
    void keywordHitsAreMergedWithVectorHits() {
        when(store.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(page("A.pdf", 1, 0.8), page("B.pdf", 2, 0.7)));
        when(keywords.search(anyString(), any(), anyInt()))
                .thenReturn(List.of(word("B.pdf", 2, true), word("C.pdf", 5, false)));
        // B steht in beiden Listen und landet vorne, C kommt nur über die Wortsuche dazu.
        assertThat(ids(rag.retrieve("Apriori", null))).containsExactly("B.pdf#2", "A.pdf#1", "C.pdf#5");
    }

    @Test
    void withoutVectorHitsOnlyFullKeywordMatchesCount() {
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        when(keywords.search(anyString(), any(), anyInt()))
                .thenReturn(List.of(word("A.pdf", 1, false), word("B.pdf", 2, true)));
        assertThat(ids(rag.retrieve("SHAP Rangfolge", null))).containsExactly("B.pdf#2");
    }

    @Test
    void onlyPartialKeywordMatchesMeanNoSource() {
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        when(keywords.search(anyString(), any(), anyInt())).thenReturn(List.of(word("A.pdf", 1, false)));
        assertThat(rag.ask("Was sagt meine Thesis zu Blockchain?", null).answer()).isEqualTo(RagService.NO_SOURCE);
        verify(client, never()).prompt();
    }

    @Test
    void hybridOffUsesVectorSearchOnly() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultSystem(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(client);
        var vectorOnly = new RagService(store, keywords, builder, props(false, 1.0));
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(page("A.pdf", 1, 0.8)));
        assertThat(ids(vectorOnly.retrieve("x", null))).containsExactly("A.pdf#1");
        verify(keywords, never()).search(anyString(), any(), anyInt());
    }

    @Test
    void courseFilterIsPassedToKeywordSearch() {
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        rag.retrieve("x", "Machine Learning");
        verify(keywords).search("x", "Machine Learning", 12);
    }

    @Test
    void lowerKeywordWeightKeepsVectorOrder() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultSystem(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(client);
        var weighted = new RagService(store, keywords, builder, props(true, 0.3));
        when(store.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(page("A.pdf", 1, 0.8), page("B.pdf", 2, 0.7)));
        when(keywords.search(anyString(), any(), anyInt()))
                .thenReturn(List.of(word("C.pdf", 5, true), word("B.pdf", 2, true)));
        // Mit Gewicht 1 läge C (Platz 1 der Wortsuche) gleichauf mit A; mit 0,3 bleibt A vorne.
        assertThat(ids(weighted.retrieve("x", null))).containsExactly("B.pdf#2", "A.pdf#1", "C.pdf#5");
    }

    @Test
    void hybridIsOffByDefault() {
        assertThat(new UniRagProperties.Retrieval(6, 0.45).hybrid()).isFalse();
    }

    @Test
    void followUpFallsBackToPreviousQuestion() {
        when(store.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of())                          // "explain that more simply" alone finds nothing
                .thenReturn(List.of(page("A.pdf", 3, 0.8)));    // previous question + follow-up does
        var p = rag.prepare("Erklär das einfacher", null, null, "Was ist Bagging? Erklär das einfacher");
        assertThat(p.hasSources()).isTrue();
        assertThat(p.userPrompt()).contains("[1] Machine Learning, A.pdf").endsWith("Frage: Erklär das einfacher");
    }

    @Test
    void finishMarksCitationsWithoutCallingTheModel() {
        when(store.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(page("A.pdf", 3, 0.8), page("B.pdf", 7, 0.6)));
        var p = rag.prepare("Was ist Bagging?", null);
        var a = RagService.finish("Bagging zieht Stichproben [1].", p);
        assertThat(a.grounded()).isTrue();
        assertThat(a.sources()).extracting(RagService.SourceRef::cited).containsExactly(true, false);
        assertThat(RagService.finish("", p).grounded()).isFalse();
        verify(client, never()).prompt();
    }

    @Test
    void collectionAndCourseBecomeOneFilter() {
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        rag.retrieve("x", "Über mich", "Bewerbungen");
        var captor = org.mockito.ArgumentCaptor.forClass(SearchRequest.class);
        verify(store).similaritySearch(captor.capture());
        assertThat(captor.getValue().getFilterExpression().toString())
                .contains("collection").contains("Über mich").contains("course").contains("Bewerbungen");
    }

    @Test
    void unknownCollectionIsRejected() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> rag.retrieve("x", "Geheim", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sourcesCarryCollectionAndUrl() {
        Document readme = Document.builder().id("gh#1").text("Jarvis README").score(0.9)
                .metadata(Map.of("file", "README.md", "page", 1, "course", "GitHub", "path", "github:Maxi3010/jarvis",
                        "collection", "Über mich", "url", "https://github.com/Maxi3010/jarvis"))
                .build();
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(readme, page("A.pdf", 1, 0.5)));
        var p = rag.prepare("Jarvis?", null);
        assertThat(p.sources().get(0).collection()).isEqualTo("Über mich");
        assertThat(p.sources().get(0).url()).isEqualTo("https://github.com/Maxi3010/jarvis");
        assertThat(p.sources().get(1).collection()).isEqualTo("Studium");    // old passage without collection
    }

    @Test
    void identityUsesCuratedCvAndKeepsOriginalQuestion() {
        var cv = Document.builder().id("cv").text("Informatik").score(0.52)
                .metadata(Map.of("collection", "Über mich", "course", "Lebenslauf", "file", "CV.pdf",
                        "path", "CV.pdf", "page", 1)).build();
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(page("noise", 1, .9), cv));
        var prepared = rag.prepare("Wer bin ich?", "Über mich", null, null);
        assertThat(prepared.hits()).containsExactly(cv);
        assertThat(prepared.userPrompt()).contains("Lebenslauf").endsWith("Frage: Wer bin ich?");
        var request = org.mockito.ArgumentCaptor.forClass(SearchRequest.class);
        verify(store).similaritySearch(request.capture());
        assertThat(request.getValue().getQuery()).contains("Lebenslauf");
        assertThat(request.getValue().getFilterExpression().toString()).contains("Über mich", "Lebenslauf");
    }

    @Test
    void identityRespectsASelectedCourseAndDoesNotFallbackToOldApplications() {
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        assertThat(rag.prepare("wer bin ich", null, null, "Alte Bewerbung").hasSources()).isFalse();
        rag.prepare("Wer bin ich?", "Studium", "Machine Learning", null);
        var request = org.mockito.ArgumentCaptor.forClass(SearchRequest.class);
        verify(store, org.mockito.Mockito.times(2)).similaritySearch(request.capture());
        assertThat(request.getValue().getFilterExpression().toString()).contains("Studium", "Machine Learning")
                .doesNotContain("Lebenslauf");
    }

    @Test
    void reviewedProfileRequiresMatchingCvAndWorksForChatAndSingleQuestions() {
        var cv = Document.builder().id("cv").text("Informatik").score(0.52)
                .metadata(Map.of("collection", "Über mich", "course", "Lebenslauf", "file", "CV.pdf",
                        "doc_id", "hash", "path", "CV.pdf", "page", 1)).build();
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(cv));
        org.springframework.test.util.ReflectionTestUtils.setField(rag, "profileDocId", "hash");
        org.springframework.test.util.ReflectionTestUtils.setField(rag, "profileSummary", "Geprüft [1].");
        var p = rag.prepare("Wer bin ich?", "Über mich", null, null);
        assertThat(rag.stream(p, List.of()).blockFirst()).isEqualTo("Geprüft [1].");
        assertThat(rag.ask("wer bin ich", null).sources().getFirst().cited()).isTrue();
        verify(client, never()).prompt();
        assertThat(rag.prepare("Who am I?", null).reviewedAnswer()).isNull();
        org.springframework.test.util.ReflectionTestUtils.setField(rag, "profileDocId", "old-hash");
        assertThat(rag.prepare("Wer bin ich?", null).reviewedAnswer()).isNull();
    }
}
