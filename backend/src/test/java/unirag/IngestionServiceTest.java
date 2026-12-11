package unirag;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import unirag.ingest.IngestionService;

/** Textbereinigung beim Import, ohne PDF/DB. */
class IngestionServiceTest {

    @Test
    void collapsesPdfWhitespace() {
        String raw = "  Background          \n\n\n\n   where    p  is   the\tforecasted  probability  \r\n of default.   ";
        assertThat(IngestionService.normalizeWhitespace(raw))
                .isEqualTo("Background\n\nwhere p is the forecasted probability\nof default.");
    }

    @Test
    void removesControlCharactersPostgresRejects() {
        assertThat(IngestionService.normalizeWhitespace("Daten\u0000bank\u0007systeme")).isEqualTo("Datenbanksysteme");
    }

    @Test
    void nullBecomesEmpty() {
        assertThat(IngestionService.normalizeWhitespace(null)).isEmpty();
    }
}
