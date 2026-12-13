package unirag.rag;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wortsuche über die Postgres-Volltextsuche, auf derselben Tabelle wie die Vektoren.
 * Findet exakte Begriffe (Namen, Abkürzungen, Fachwörter), an denen Embeddings oft vorbeigehen.
 * Textkonfiguration "english": englische Wörter werden auf ihren Stamm gebracht,
 * deutsche Wörter werden nur exakt gefunden.
 */
@Repository
public class KeywordSearch {

    private static final Logger log = LoggerFactory.getLogger(KeywordSearch.class);

    static final String INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS vector_store_content_fts
            ON vector_store USING gin (to_tsvector('english', content))""";

    // any_q: mindestens ein Begriff kommt vor (für die Rangfolge),
    // all_terms: alle Begriffe kommen vor (strenger, für Fragen ohne Vektor-Treffer).
    private static final String SEARCH_SQL = """
            WITH q AS (
              SELECT replace(plainto_tsquery('english', ?)::text, '&', '|') AS any_txt,
                     plainto_tsquery('english', ?) AS all_q
            )
            SELECT v.id::text AS id, v.content, v.metadata::text AS metadata,
                   to_tsvector('english', v.content) @@ q.all_q AS all_terms
            FROM vector_store v, q
            WHERE q.any_txt <> ''
              AND to_tsvector('english', v.content) @@ q.any_txt::tsquery
              %s
            ORDER BY ts_rank_cd(to_tsvector('english', v.content), q.any_txt::tsquery) DESC
            LIMIT ?""";

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    /** Ein Treffer; {@code allTerms} = alle Suchbegriffe stehen im Text. */
    public record Hit(Document document, boolean allTerms) {}

    private final JdbcTemplate jdbc;
    private final JsonMapper json = JsonMapper.builder().build();

    // VectorStore als Abhängigkeit: die Tabelle muss angelegt sein, bevor wir den Index bauen.
    public KeywordSearch(JdbcTemplate jdbc, VectorStore vectorStore) {
        this.jdbc = jdbc;
        try {
            jdbc.execute(INDEX_SQL);
        } catch (RuntimeException e) {
            log.warn("Volltext-Index konnte nicht angelegt werden, Wortsuche ist langsamer: {}", e.getMessage());
        }
    }

    /** Beste Treffer zuerst. {@code course} = null für alle Fächer. */
    public List<Hit> search(String question, String course, int limit) {
        boolean byCourse = course != null && !course.isBlank();
        String sql = SEARCH_SQL.formatted(byCourse ? "AND v.metadata->>'course' = ?" : "");
        Object[] args = byCourse
                ? new Object[] {question, question, course, limit}
                : new Object[] {question, question, limit};
        return jdbc.query(sql, (rs, i) -> new Hit(
                Document.builder()
                        .id(rs.getString("id"))
                        .text(rs.getString("content"))
                        .metadata(json.readValue(rs.getString("metadata"), MAP))
                        .build(),
                rs.getBoolean("all_terms")), args);
    }
}
