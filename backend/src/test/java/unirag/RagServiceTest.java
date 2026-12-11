package unirag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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

import unirag.rag.RagService;

/** Schnelle Tests ohne DB/LLM: Quellenlogik und "kein Beleg"-Pfad. */
class RagServiceTest {

    VectorStore store = mock(VectorStore.class);
    ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
    RagService rag;

    @BeforeEach
    void setUp() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.defaultSystem(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(client);
        var props = new UniRagProperties("", new UniRagProperties.Retrieval(6, 0.45), "/tmp",
                List.of(new UniRagProperties.Source("x", "Machine Learning", "4", false, List.of())));
        rag = new RagService(store, builder, props);
    }

    private static Document page(String file, int page, double score) {
        return Document.builder().text("Inhalt " + file + " " + page).score(score)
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
}
