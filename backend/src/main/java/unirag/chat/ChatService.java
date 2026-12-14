package unirag.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;

import reactor.core.Disposable;

import unirag.chat.ChatStore.Chat;
import unirag.chat.ChatStore.ChatMessage;
import unirag.rag.RagService;
import unirag.rag.RagService.Answer;
import unirag.rag.RagService.Prepared;
import unirag.rag.RagService.SourceRef;

/**
 * One chat turn: store the question, search, stream the answer, store the answer.
 * The answer is stored in every case (finished, failed, stopped), so nothing generated gets lost.
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    /** Receives the events of one turn, in this order: started, sources?, token*, then done or error. */
    public interface Listener {
        /** The question is stored; its id lets the client edit it or regenerate the answer later. */
        void started(long questionId);

        void sources(List<SourceRef> sources);

        void token(String text);

        void done(long messageId, Answer answer, boolean stopped);

        void error(String message);
    }

    /** Thrown by a {@link Listener} when the client is gone; the turn is then treated as stopped. */
    public static class ClientGone extends RuntimeException {
        public ClientGone(Throwable cause) {
            super(cause);
        }
    }

    public static class NoSuchChat extends RuntimeException {
        public NoSuchChat(long id) {
            super("Chat " + id + " gibt es nicht.");
        }
    }

    /** A running turn. {@link #stop()} cancels generation and keeps the partial answer. */
    public interface Turn {
        void stop();
    }

    private final ChatStore store;
    private final RagService rag;
    private final ChatProperties props;

    public ChatService(ChatStore store, RagService rag, ChatProperties props) {
        this.store = store;
        this.rag = rag;
        this.props = props;
    }

    /**
     * Sends a question. With {@code replaceFrom} the message with this id and everything after it
     * is deleted first: editing a question or regenerating an answer.
     */
    public Turn send(long chatId, String question, Long replaceFrom, Listener listener) {
        Chat chat = store.find(chatId).orElseThrow(() -> new NoSuchChat(chatId));
        if (replaceFrom != null) {
            store.deleteFrom(chatId, replaceFrom);
        }
        List<ChatMessage> earlier = store.messages(chatId);
        long questionId = store.add(chatId, "user", question, false, false, List.of());
        listener.started(questionId);
        if (ChatStore.NEW_CHAT_TITLE.equals(chat.title())) {
            store.rename(chatId, title(question));
        }

        String previousQuestion = earlier.reversed().stream()
                .filter(m -> m.role().equals("user")).map(ChatMessage::content).findFirst().orElse(null);
        Prepared prepared = rag.prepare(question, chat.collection(), chat.course(),
                previousQuestion == null ? null : previousQuestion + "\n" + question);
        if (!prepared.hasSources()) {
            // Nothing similar enough: answer "no evidence" without asking the model.
            Answer none = new Answer(RagService.NO_SOURCE, false, List.of());
            long id = store.add(chatId, "assistant", none.answer(), false, false, List.of());
            listener.done(id, none, false);
            return () -> { };
        }
        listener.sources(prepared.sources());

        StringBuilder text = new StringBuilder();
        AtomicBoolean finished = new AtomicBoolean();
        Runnable saveStopped = () -> {
            if (finished.compareAndSet(false, true) && !text.isEmpty()) {
                Answer partial = RagService.finish(text.toString(), prepared);
                store.add(chatId, "assistant", partial.answer(), partial.grounded(), true, partial.sources());
            }
        };

        Disposable subscription = rag.stream(prepared, history(earlier)).subscribe(
                token -> {
                    text.append(token);
                    listener.token(token);
                },
                err -> {
                    if (err instanceof ClientGone) {
                        saveStopped.run();
                        return;
                    }
                    log.warn("Answer for chat {} failed", chatId, err);
                    saveStopped.run();
                    listener.error("Das Sprachmodell hat nicht geantwortet: " + err.getMessage());
                },
                () -> {
                    if (!finished.compareAndSet(false, true)) {
                        return;
                    }
                    Answer answer = RagService.finish(text.toString(), prepared);
                    long id = store.add(chatId, "assistant", answer.answer(), answer.grounded(), false,
                            answer.sources());
                    listener.done(id, answer, false);
                });

        return () -> {
            subscription.dispose();
            saveStopped.run();
        };
    }

    /** Earlier turns as prompt messages, newest first until {@code historyChars} is used up. */
    List<Message> history(List<ChatMessage> earlier) {
        List<Message> kept = new ArrayList<>();
        int budget = props.historyChars();
        for (ChatMessage m : earlier.reversed()) {
            budget -= m.content().length();
            if (budget < 0) {
                break;
            }
            kept.add(m.role().equals("user") ? new UserMessage(m.content()) : new AssistantMessage(m.content()));
        }
        return kept.reversed();
    }

    /** Chat title from the first question: one line, at most 60 characters. */
    static String title(String question) {
        String line = question.strip().replaceAll("\\s+", " ");
        return line.length() <= 60 ? line : line.substring(0, 59).strip() + "…";
    }
}
