package unirag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.document.Document;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import unirag.chat.ChatProperties;
import unirag.chat.ChatService;
import unirag.chat.ChatStore;
import unirag.rag.RagService;
import unirag.rag.RagService.Answer;
import unirag.rag.RagService.SourceRef;

/** Chat turns without DB and LLM. */
class ChatServiceTest {

    ChatStore store = mock(ChatStore.class);
    RagService rag = mock(RagService.class);
    ChatService chats = new ChatService(store, rag, new ChatProperties(null));
    Recorder events = new Recorder();

    static class Recorder implements ChatService.Listener {
        List<String> log = new ArrayList<>();
        Answer answer;
        boolean failOnToken;

        public void started(long id) { log.add("started:" + id); }

        public void sources(List<SourceRef> s) { log.add("sources:" + s.size()); }

        public void token(String t) {
            if (failOnToken) throw new ChatService.ClientGone(new java.io.IOException("gone"));
            log.add("token:" + t);
        }

        public void done(long id, Answer a, boolean stopped) { answer = a; log.add("done:" + id); }

        public void error(String m) { log.add("error"); }
    }

    private static RagService.Prepared withSources() {
        Document d = Document.builder().id("A#3").text("Bagging zieht Stichproben").score(0.8)
                .metadata(Map.of("file", "A.pdf", "page", 3, "course", "ML", "path", "x/A.pdf")).build();
        SourceRef ref = new SourceRef(1, "ML", "A.pdf", "x/A.pdf", "Seite", 3, 3, 0.8, false, "Bagging");
        return new RagService.Prepared(List.of(d), List.of(ref), "Quellen ... Frage: x");
    }

    private static ChatStore.ChatMessage msg(long id, String role, String text) {
        return new ChatStore.ChatMessage(id, role, text, false, false, List.of(), Instant.now());
    }

    @BeforeEach
    void setUp() {
        when(store.find(1L)).thenReturn(Optional.of(new ChatStore.Chat(1, ChatStore.NEW_CHAT_TITLE, null, null, Instant.now())));
        when(store.add(anyLong(), anyString(), anyString(), anyBoolean(), anyBoolean(), anyList())).thenReturn(42L);
    }

    @Test
    void answerIsStreamedAndStored() {
        when(store.messages(1L)).thenReturn(List.of());
        when(rag.prepare(eq("Was ist Bagging?"), isNull(), isNull(), isNull())).thenReturn(withSources());
        when(rag.stream(any(), anyList())).thenReturn(Flux.just("Stichproben ", "[1]."));

        chats.send(1L, "Was ist Bagging?", null, events);

        assertThat(events.log).containsExactly("started:42", "sources:1", "token:Stichproben ", "token:[1].", "done:42");
        assertThat(events.answer.grounded()).isTrue();
        assertThat(events.answer.sources().getFirst().cited()).isTrue();
        verify(store).add(1L, "user", "Was ist Bagging?", false, false, List.of());
        verify(store).add(eq(1L), eq("assistant"), eq("Stichproben [1]."), eq(true), eq(false), anyList());
        verify(store).rename(1L, "Was ist Bagging?");
    }

    @Test
    void noSourcesMeansNoModelCall() {
        when(store.messages(1L)).thenReturn(List.of());
        when(rag.prepare(anyString(), any(), any(), any())).thenReturn(new RagService.Prepared(List.of(), List.of(), null));

        chats.send(1L, "Blockchain?", null, events);

        assertThat(events.log).containsExactly("started:42", "done:42");
        assertThat(events.answer.answer()).isEqualTo(RagService.NO_SOURCE);
        verify(rag, never()).stream(any(), anyList());
    }

    @Test
    void followUpSearchFallsBackToPreviousQuestion() {
        when(store.messages(1L)).thenReturn(List.of(msg(1, "user", "Was ist Bagging?"), msg(2, "assistant", "Stichproben [1].")));
        when(rag.prepare(anyString(), any(), any(), any())).thenReturn(new RagService.Prepared(List.of(), List.of(), null));

        chats.send(1L, "Und einfacher?", null, events);

        verify(rag).prepare("Und einfacher?", null, null, "Was ist Bagging?\nUnd einfacher?");
    }

    @Test
    void editDeletesTheTailFirst() {
        when(store.messages(1L)).thenReturn(List.of());
        when(rag.prepare(anyString(), any(), any(), any())).thenReturn(new RagService.Prepared(List.of(), List.of(), null));

        chats.send(1L, "Neue Frage", 7L, events);

        verify(store).deleteFrom(1L, 7L);
    }

    @Test
    void clientGoneStopsAndKeepsPartialAnswer() {
        when(store.messages(1L)).thenReturn(List.of());
        when(rag.prepare(anyString(), any(), any(), any())).thenReturn(withSources());
        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();
        when(rag.stream(any(), anyList())).thenReturn(sink.asFlux());

        chats.send(1L, "Was ist Bagging?", null, events);
        sink.tryEmitNext("Stichproben ");
        events.failOnToken = true;
        sink.tryEmitNext("[1]");

        verify(store).add(eq(1L), eq("assistant"), eq("Stichproben [1]"), eq(true), eq(true), anyList());
        assertThat(events.log).doesNotContain("error").noneMatch(s -> s.startsWith("done"));
    }

    @Test
    void stopKeepsPartialAnswerOnce() {
        when(store.messages(1L)).thenReturn(List.of());
        when(rag.prepare(anyString(), any(), any(), any())).thenReturn(withSources());
        Sinks.Many<String> sink = Sinks.many().unicast().onBackpressureBuffer();
        when(rag.stream(any(), anyList())).thenReturn(sink.asFlux());

        var turn = chats.send(1L, "Was ist Bagging?", null, events);
        sink.tryEmitNext("Halb");
        turn.stop();
        turn.stop();
        sink.tryEmitComplete();

        verify(store).add(eq(1L), eq("assistant"), eq("Halb"), eq(false), eq(true), anyList());
        assertThat(events.log).noneMatch(s -> s.startsWith("done"));
    }

    @Test
    void historyKeepsNewestTurnsWithinBudget() {
        var small = new ChatService(store, rag, new ChatProperties(25));
        when(store.messages(1L)).thenReturn(List.of(
                msg(1, "user", "Alte Frage, sehr lang ......"),
                msg(2, "assistant", "Antwort eins"),
                msg(3, "user", "Frage zwei")));
        when(rag.prepare(anyString(), any(), any(), any())).thenReturn(withSources());
        var captured = new ArrayList<List<Message>>();
        when(rag.stream(any(), anyList())).thenAnswer(inv -> {
            captured.add(inv.getArgument(1));
            return Flux.empty();
        });

        small.send(1L, "Frage drei", null, events);

        assertThat(captured.getFirst()).extracting(Message::getText).containsExactly("Antwort eins", "Frage zwei");
    }
}
