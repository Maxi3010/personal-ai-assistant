package unirag;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import unirag.chat.ChatStore;
import unirag.rag.RagService.SourceRef;

/**
 * Runs against a real Postgres (no pgvector needed), e.g.
 * {@code UNIRAG_TEST_PG=jdbc:postgresql://localhost:5432/unirag?user=unirag&password=unirag}.
 * The docker-compose database works too; the test only touches the chat tables of its own chats.
 */
@EnabledIfEnvironmentVariable(named = "UNIRAG_TEST_PG", matches = ".+")
class ChatStoreTest {

    ChatStore store;

    @BeforeEach
    void setUp() {
        var ds = new DriverManagerDataSource(System.getenv("UNIRAG_TEST_PG"));
        store = new ChatStore(new JdbcTemplate(ds));
    }

    @Test
    void messagesRoundTripAndDeleteFromCutsTheTail() {
        var chat = store.create("Studium", "Machine Learning");
        assertThat(chat.title()).isEqualTo(ChatStore.NEW_CHAT_TITLE);
        var src = new SourceRef(1, "Machine Learning", "A.pdf", "x/A.pdf", "Seite", 3, 3, 0.8, true, "Inhalt");
        long q1 = store.add(chat.id(), "user", "Was ist Bagging?", false, false, List.of());
        store.add(chat.id(), "assistant", "Stichproben [1].", true, false, List.of(src));
        long q2 = store.add(chat.id(), "user", "Und Boosting?", false, false, List.of());
        store.add(chat.id(), "assistant", "Halb fer", false, true, List.of());

        var all = store.messages(chat.id());
        assertThat(all).extracting(ChatStore.ChatMessage::role).containsExactly("user", "assistant", "user", "assistant");
        assertThat(all.get(1).sources()).containsExactly(src);
        assertThat(all.get(3).stopped()).isTrue();

        assertThat(store.deleteFrom(chat.id(), q2)).isEqualTo(2);
        assertThat(store.messages(chat.id())).extracting(ChatStore.ChatMessage::id).first().isEqualTo(q1);
        assertThat(store.messages(chat.id())).hasSize(2);

        assertThat(chat.collection()).isEqualTo("Studium");
        assertThat(store.setScope(chat.id(), "Über mich", null)).isTrue();
        assertThat(store.find(chat.id())).get().extracting(ChatStore.Chat::collection).isEqualTo("Über mich");
        assertThat(store.rename(chat.id(), "Bagging")).isTrue();
        assertThat(store.find(chat.id())).get().extracting(ChatStore.Chat::title).isEqualTo("Bagging");
        assertThat(store.list()).extracting(ChatStore.Chat::id).contains(chat.id());

        assertThat(store.delete(chat.id())).isTrue();
        assertThat(store.messages(chat.id())).isEmpty();      // cascade
        assertThat(store.find(chat.id())).isEmpty();
    }
}
