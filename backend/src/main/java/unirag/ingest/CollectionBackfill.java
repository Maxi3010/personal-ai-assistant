package unirag.ingest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import unirag.UniRagProperties;

/**
 * Passages imported before collections existed have no "collection" in their metadata.
 * On startup they are put into the default collection, so filters work without a reimport.
 */
@Component
public class CollectionBackfill {

    private static final Logger log = LoggerFactory.getLogger(CollectionBackfill.class);

    static final String SQL = """
            UPDATE vector_store
            SET metadata = metadata || jsonb_build_object('collection', ?::text)
            WHERE NOT (metadata ? 'collection')""";

    // VectorStore as a dependency: the table must exist before we update it.
    public CollectionBackfill(JdbcTemplate jdbc, VectorStore vectorStore) {
        try {
            int n = jdbc.update(SQL, UniRagProperties.DEFAULT_COLLECTION);
            if (n > 0) {
                log.info("{} passages assigned to collection '{}'", n, UniRagProperties.DEFAULT_COLLECTION);
            }
        } catch (RuntimeException e) {
            log.warn("Could not assign old passages to a collection: {}", e.getMessage());
        }
    }
}
