# Uni-RAG

## Ziel

Ein Assistent für Maximilians Studienunterlagen. Er sucht zu einer Frage passende Textstellen und erstellt daraus eine Antwort mit überprüfbaren Quellenangaben. Fehlt eine passende Quelle, soll die Antwort das klar sagen.

## Bestätigte Entscheidungen

- 2026-12-10: Es wird eine App mit Frontend für Handy und PC gebaut. Im Backend laufen RAG und ein LLM.
- 2026-12-10: Maximilian hat den Start der Umsetzung freigegeben („kannst gleich“).
- 2026-12-10: Backend in Java mit Spring Boot und Spring AI, Vektor-DB PgVector.

## Vorläufig (Vorschlag von Claude, noch nicht bestätigt)

- Embeddings lokal über Ollama `bge-m3`.
- Antwortmodell per Profil umschaltbar: `claude` (Claude-API, Standard) oder `local` (Ollama `qwen3:8b`). **Offen:** Darf die Claude-API genutzt werden oder muss alles lokal bleiben?
- Erster Umfang: Bachelorarbeit (PDF), 4. Semester Machine Learning (Lectures) und Data Mining (slides). **Offen:** Passen diese zwei Lehrveranstaltungen?
- Frontend: responsive Web-App (PWA) direkt aus Spring Boot, am Handy über WLAN erreichbar und installierbar. Zugriff über Zugangscode (`UNIRAG_TOKEN`).

## Technische Erkenntnisse

- Chunking: eine PDF-Seite = ein Chunk. Folien haben wenig Text pro Seite, und die Seite ist zugleich die Quellenangabe.
- Seitenangaben sind PDF-Seitenindex. In der Bachelorarbeit ist die gedruckte Seitenzahl meist um 1 kleiner.
- Dubletten wie `clustering - Kopie.pdf` werden per Inhalts-Hash übersprungen.
- Manche Folien bauen sich schrittweise auf (z. B. `Feature selection.pdf`): viele fast gleiche Seiten. Später ggf. zusammenfassen.
- `Feature selection.pdf` stammt von der Heriot-Watt University (fremdes Material): nicht in eine öffentliche Demo.
- pptx, ipynb und R-Dateien werden noch nicht importiert.

## Besprochener Stand (ursprünglich)

- Erste Demo-Frage: „Wie habe ich in meiner Bachelorarbeit geprüft, ob die SHAP-Rangfolge stabil bleibt?“ Die Antwort soll Dokument und Seite nennen (Belegseiten: PDF 40–41 Methode, 47–50 Ergebnisse).
- In der Demo auch Fragen ohne Beleg testen. Die private Sammlung kann lokal bleiben. Für eine öffentliche Demo nur eigene oder freigegebene Beispiele verwenden.

## Quellen

- [Spring AI – Retrieval Augmented Generation](https://docs.spring.io/spring-ai/reference/api/retrieval-augmented-generation.html)
- [Spring AI – Dokumentimport](https://docs.spring.io/spring-ai/reference/api/etl-pipeline.html)
