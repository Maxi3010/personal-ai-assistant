package unirag.web;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import unirag.UniRagProperties;
import unirag.chat.ChatService;
import unirag.chat.ChatService.ClientGone;
import unirag.chat.ChatService.NoSuchChat;
import unirag.chat.ChatStore;
import unirag.rag.RagService.Answer;
import unirag.rag.RagService.SourceRef;

/**
 * Chats with history. An answer is streamed as Server-Sent Events:
 * {@code started} (id of the stored question), {@code sources} (numbered passages), {@code token} (piece of text), then {@code done} or {@code error}.
 * The web app reads the stream with fetch, so the access token header works.
 * Closing the connection stops the answer; what was generated so far is kept.
 */
@RestController
@RequestMapping("/api/chats")
public class ChatController {

    /** Long enough for a slow first token on the laptop GPU. */
    private static final Duration ANSWER_TIMEOUT = Duration.ofMinutes(10);

    private final ChatStore store;
    private final ChatService chats;
    private final UniRagProperties props;

    public ChatController(ChatStore store, ChatService chats, UniRagProperties props) {
        this.store = store;
        this.chats = chats;
        this.props = props;
    }

    public record NewChat(String collection, String course) {}

    public record Rename(@NotBlank @Size(max = 200) String title, String collection, String course) {}

    /** {@code replaceFrom}: id of the first message to drop before sending (edit / regenerate). */
    public record Send(@NotBlank @Size(max = 2000) String question, Long replaceFrom) {}

    public record ChatView(ChatStore.Chat chat, List<ChatStore.ChatMessage> messages) {}

    @GetMapping
    public List<ChatStore.Chat> list() {
        return store.list();
    }

    @PostMapping
    public ChatStore.Chat create(@RequestBody(required = false) NewChat req) {
        String collection = req == null ? null : req.collection();
        String course = req == null ? null : req.course();
        checkScope(collection, course);
        return store.create(collection, course);
    }

    @GetMapping("/{id}")
    public ChatView get(@PathVariable long id) {
        var chat = store.find(id).orElseThrow(() -> new NoSuchChat(id));
        return new ChatView(chat, store.messages(id));
    }

    @PatchMapping("/{id}")
    public ChatStore.Chat update(@PathVariable long id, @Valid @RequestBody Rename req) {
        checkScope(req.collection(), req.course());
        if (!store.rename(id, req.title().strip())) {
            throw new NoSuchChat(id);
        }
        store.setScope(id, req.collection(), req.course());
        return store.find(id).orElseThrow(() -> new NoSuchChat(id));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable long id) {
        if (!store.delete(id)) {
            throw new NoSuchChat(id);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/send")
    public SseEmitter send(@PathVariable long id, @Valid @RequestBody Send req) {
        SseEmitter emitter = new SseEmitter(ANSWER_TIMEOUT.toMillis());
        ChatService.Turn turn = chats.send(id, req.question().strip(), req.replaceFrom(), new ChatService.Listener() {
            @Override
            public void started(long questionId) {
                emit(emitter, "started", Map.of("questionId", questionId));
            }

            @Override
            public void sources(List<SourceRef> sources) {
                emit(emitter, "sources", sources);
            }

            @Override
            public void token(String text) {
                emit(emitter, "token", Map.of("text", text));
            }

            @Override
            public void done(long messageId, Answer answer, boolean stopped) {
                emit(emitter, "done", Map.of("messageId", messageId, "answer", answer.answer(),
                        "grounded", answer.grounded(), "sources", answer.sources()));
                emitter.complete();
            }

            @Override
            public void error(String message) {
                try {
                    emit(emitter, "error", Map.of("error", message));
                    emitter.complete();
                } catch (ClientGone ignored) {
                    // nobody left to tell
                }
            }
        });
        emitter.onTimeout(turn::stop);
        emitter.onError(e -> turn.stop());
        return emitter;
    }

    private static void emit(SseEmitter emitter, String event, Object data) {
        try {
            synchronized (emitter) {
                emitter.send(SseEmitter.event().name(event).data(data));
            }
        } catch (IOException | IllegalStateException e) {
            throw new ClientGone(e);
        }
    }

    private void checkScope(String collection, String course) {
        if (collection != null && !collection.isBlank() && !props.collections().containsKey(collection)) {
            throw new IllegalArgumentException("Unbekannte Sammlung: " + collection);
        }
        if (course != null && !course.isBlank() && !props.courses().contains(course)) {
            throw new IllegalArgumentException("Unbekannte Lehrveranstaltung: " + course);
        }
    }

    @ExceptionHandler(NoSuchChat.class)
    public ResponseEntity<Map<String, String>> notFound(NoSuchChat e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
}
