# Virtual Assistant (früher Uni-RAG)

## Ziel

Maximilians persönlicher KI-Assistent, komplett lokal. Er soll können:

- Wissensbasis über eigene Dokumente: das Studium ist die erste Sammlung, weitere folgen (z. B. Notizen, Bewerbungen, Verträge), filterbar nach Sammlung.
- Lern-Skills: `/tutor`, `/quiz`, `/karteikarten` aus dem eigenen Material (Vorbild: VakaruGIT/personal-ai, Skills als Markdown).
- Chat mit Verlauf als App auf Handy und PC.
- Später Werkzeug für Jarvis (github.com/Maxi3010/jarvis), damit Fragen per Sprache gehen.

Grundregel bleibt: Antworten nur aus gefundenen Stellen, mit überprüfbaren Quellenangaben. Fehlt eine passende Quelle, sagt die Antwort das klar.

## Bestätigte Entscheidungen

- 2026-12-10: Es wird eine App mit Frontend für Handy und PC gebaut. Im Backend laufen RAG und ein LLM.
- 2026-12-10: Maximilian hat den Start der Umsetzung freigegeben („kannst gleich“).
- 2026-12-10: Backend in Java mit Spring Boot und Spring AI, Vektor-DB PgVector.
- 2026-12-10: Antwortmodell komplett lokal (Ollama qwen3:8b, Profil local)
- 2026-12-11: Umfang: das ganze Bachelorstudium (alle Semester, Bachelorarbeit). Nicht: Internship (Bewerbungen) und Transcripts (Noten).
- 2026-12-11: GitHub-Repo Maxi3010/uni-rag bleibt privat. Commits ohne Co-Authored-By-/Claude-Zeile.
- 2026-12-14: Neues Ziel persönlicher KI-Assistent statt nur Uni-Suche (Umfang oben). Name „Virtual Assistant“, Repo wird zu Maxi3010/virtual-assistant. Jarvis-Anbindung kommt später. Code-Namen (`unirag`, `UNIRAG_TOKEN`) bleiben vorerst.

## Vorläufig (Vorschlag von Claude, noch nicht bestätigt)

- Embeddings lokal über Ollama `bge-m3`.
- Frontend: responsive Web-App (PWA) direkt aus Spring Boot, am Handy über WLAN erreichbar und installierbar. Zugriff über Zugangscode (`UNIRAG_TOKEN`).

## Technische Erkenntnisse

- Chunking: eine PDF-Seite = ein Chunk. Folien haben wenig Text pro Seite, und die Seite ist zugleich die Quellenangabe.
- Seitenangaben sind PDF-Seitenindex. In der Bachelorarbeit ist die gedruckte Seitenzahl meist um 1 kleiner.
- Dubletten wie `clustering - Kopie.pdf` werden per Inhalts-Hash übersprungen.
- Manche Folien bauen sich schrittweise auf (z. B. `Feature selection.pdf`): viele fast gleiche Seiten. Später ggf. zusammenfassen.
- `Feature selection.pdf` stammt von der Heriot-Watt University (fremdes Material): nicht in eine öffentliche Demo.
- Formate: pdf (Seite), pptx (Folie), docx/Text/Code (Abschnitt ~1500 Zeichen), ipynb (Zellen). csv, Bilder, zip usw. werden übersprungen.
- Fach = 2. Ordnerebene unter dem Semester-Ordner. Ordnernamen mit Tippfehlern ergeben doppelte Fächer (z. B. „Algorithmn and Data Structure“ / „Algorthmns and Data Structures“).
- pptx/docx neben einer gleichnamigen PDF werden übersprungen (PDF hat zitierbare Seiten).
- Manche PDFs enthalten NUL-Zeichen, die PostgreSQL ablehnt: werden beim Import entfernt.
- Eigene Pfade, Quellen und Zugangscode stehen in `backend/config/application-local.yml` (nicht im Repo).
- 2026-12-13 Hybrid-Suche: Vektorsuche + Postgres-Volltext (Konfiguration `english`, auf Maximilians Wunsch), gemischt per Reciprocal Rank Fusion (k = 60). Ohne Vektor-Treffer zählen nur Stellen, die alle Suchbegriffe enthalten. GIN-Index `vector_store_content_fts` wird beim Start angelegt, kein Neuimport nötig. Idee aus VakaruGIT/personal-ai.
- 2026-12-14 Eval mit echten Daten: Hit@k 100 % mit und ohne Hybrid, aber Hybrid (Gewicht 1) holte fachfremde Seiten nach oben (z. B. Labor-v1.3 (5).pdf, Inhaltsverzeichnis der Thesis). Deshalb `hybrid: false` als Standard und `keyword-weight` einstellbar; Eval misst jetzt auch Hit@1 und MRR.
- Mit GPU (RTX 3060, 6 GB) ca. 20–70 s pro Antwort; qwen3 mit `think: false`. Ollama-Server über die Ollama-App starten, nicht selbst per `ollama serve` aus einer Sitzung (sah die GPU nicht).

## Besprochener Stand (ursprünglich)

- Erste Demo-Frage: „Wie habe ich in meiner Bachelorarbeit geprüft, ob die SHAP-Rangfolge stabil bleibt?“ Die Antwort soll Dokument und Seite nennen (Belegseiten: PDF 40–41 Methode, 47–50 Ergebnisse).
- In der Demo auch Fragen ohne Beleg testen. Die private Sammlung kann lokal bleiben. Für eine öffentliche Demo nur eigene oder freigegebene Beispiele verwenden.

## Quellen

- [Spring AI – Retrieval Augmented Generation](https://docs.spring.io/spring-ai/reference/api/retrieval-augmented-generation.html)
- [Spring AI – Dokumentimport](https://docs.spring.io/spring-ai/reference/api/etl-pipeline.html)
