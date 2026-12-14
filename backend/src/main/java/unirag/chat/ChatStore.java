package unirag.chat;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import unirag.rag.RagService.SourceRef;

/**
 * Chats and their messages in Postgres, next to the vectors.
 * Tables are created on startup, so an existing database needs no migration step.
 */
@Repository
public class ChatStore {

    public static final String NEW_CHAT_TITLE = "Neuer Chat";

    static final String SCHEMA_SQL = """
            CREATE TABLE IF NOT EXISTS chat (
              id          bigserial PRIMARY KEY,
              title       text        NOT NULL,
              course      text,
              created_at  timestamptz NOT NULL DEFAULT now(),
              updated_at  timestamptz NOT NULL DEFAULT now()
            );
            CREATE TABLE IF NOT EXISTS chat_message (
              id          bigserial PRIMARY KEY,
              chat_id     bigint      NOT NULL REFERENCES chat(id) ON DELETE CASCADE,
              role        text        NOT NULL CHECK (role IN ('user', 'assistant')),
              content     text        NOT NULL,
              grounded    boolean     NOT NULL DEFAULT false,
              stopped     boolean     NOT NULL DEFAULT false,
              sources     jsonb       NOT NULL DEFAULT '[]',
              created_at  timestamptz NOT NULL DEFAULT now()
            );
            CREATE INDEX IF NOT EXISTS chat_message_chat ON chat_message (chat_id, id);
            ALTER TABLE chat ADD COLUMN IF NOT EXISTS collection text;
            """;

    /** A chat; {@code collection} and {@code course} restrict the search (null = everything). */
    public record Chat(long id, String title, String collection, String course, Instant updatedAt) {}

    /** One message. For the assistant: {@code grounded}, {@code stopped} (cut off by the user) and its sources. */
    public record ChatMessage(long id, String role, String content, boolean grounded, boolean stopped,
                              List<SourceRef> sources, Instant createdAt) {}

    private static final TypeReference<List<SourceRef>> SOURCES = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    public ChatStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.execute(SCHEMA_SQL);
    }

    public List<Chat> list() {
        return jdbc.query("SELECT id, title, collection, course, updated_at FROM chat ORDER BY updated_at DESC, id DESC",
                ChatStore::chat);
    }

    public Optional<Chat> find(long id) {
        return jdbc.query("SELECT id, title, collection, course, updated_at FROM chat WHERE id = ?", ChatStore::chat, id)
                .stream().findFirst();
    }

    public Chat create(String collection, String course) {
        return jdbc.queryForObject("""
                INSERT INTO chat (title, collection, course) VALUES (?, ?, ?)
                RETURNING id, title, collection, course, updated_at""",
                ChatStore::chat, NEW_CHAT_TITLE, blankToNull(collection), blankToNull(course));
    }

    public boolean rename(long id, String title) {
        return jdbc.update("UPDATE chat SET title = ? WHERE id = ?", title, id) == 1;
    }

    public boolean setScope(long id, String collection, String course) {
        return jdbc.update("UPDATE chat SET collection = ?, course = ? WHERE id = ?",
                blankToNull(collection), blankToNull(course), id) == 1;
    }

    public boolean delete(long id) {
        return jdbc.update("DELETE FROM chat WHERE id = ?", id) == 1;
    }

    public List<ChatMessage> messages(long chatId) {
        return jdbc.query("""
                SELECT id, role, content, grounded, stopped, sources::text AS sources, created_at
                FROM chat_message WHERE chat_id = ? ORDER BY id""", this::message, chatId);
    }

    /** Stores a message and marks the chat as recently used. Returns the new message id. */
    public long add(long chatId, String role, String content, boolean grounded, boolean stopped,
                    List<SourceRef> sources) {
        Long id = jdbc.queryForObject("""
                INSERT INTO chat_message (chat_id, role, content, grounded, stopped, sources)
                VALUES (?, ?, ?, ?, ?, ?::jsonb) RETURNING id""",
                Long.class, chatId, role, content, grounded, stopped, json.writeValueAsString(sources));
        jdbc.update("UPDATE chat SET updated_at = now() WHERE id = ?", chatId);
        return id;
    }

    /**
     * Deletes the message {@code fromMessageId} and everything after it in this chat.
     * Used to edit a question or regenerate an answer.
     */
    public int deleteFrom(long chatId, long fromMessageId) {
        return jdbc.update("DELETE FROM chat_message WHERE chat_id = ? AND id >= ?", chatId, fromMessageId);
    }

    private static Chat chat(ResultSet rs, int row) throws SQLException {
        return new Chat(rs.getLong("id"), rs.getString("title"), rs.getString("collection"), rs.getString("course"),
                instant(rs.getTimestamp("updated_at")));
    }

    private ChatMessage message(ResultSet rs, int row) throws SQLException {
        String src = rs.getString("sources");
        return new ChatMessage(rs.getLong("id"), rs.getString("role"), rs.getString("content"),
                rs.getBoolean("grounded"), rs.getBoolean("stopped"),
                src == null ? List.of() : json.readValue(src, SOURCES),
                instant(rs.getTimestamp("created_at")));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
