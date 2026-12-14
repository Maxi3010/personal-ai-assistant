# Virtual Assistant

Maximilians persönlicher KI-Assistent, komplett lokal auf dem eigenen Laptop. Er kennt deine Dokumente und antwortet mit Dokument und Seite als Beleg. Läuft am PC und im Handy-Browser (als App installierbar).

**Was er können soll:**

- **Wissensbasis über eigene Dokumente:** heute das ganze Bachelorstudium, später weitere Sammlungen (z. B. Notizen, Bewerbungen, Verträge), nach Sammlung filterbar.
- **Lern-Skills:** `/tutor` erklärt ein Thema, `/quiz` und `/karteikarten` fragen dich aus deinem Material ab.
- **Chat mit Verlauf** auf Handy und PC, Antwortmodell lokal über Ollama.
- **Werkzeug für [Jarvis](https://github.com/Maxi3010/jarvis):** später per Sprache fragen.

Heute fertig ist die Wissensbasis über das Studium (früher „Uni-RAG“). Konfiguration und Umgebungsvariablen heißen deshalb noch `unirag` / `UNIRAG_TOKEN`.

```mermaid
flowchart LR
    subgraph Laptop["Dein Laptop"]
        direction LR
        UI["Handy / PC<br/>Web-App (PWA)"]
        API["Spring Boot<br/>/api/ask · Zugangscode"]
        RAG["RagService<br/>Vektorsuche (+ Wortsuche) · Top 6"]
        ING["IngestionService<br/>/api/ingest"]
        DOCS[("Unterlagen<br/>PDF · pptx · docx · ipynb · Code")]
        EMB["Ollama · bge-m3<br/>Text → Vektor"]
        DB[("PgVector<br/>Docker")]
        LLM["Ollama · qwen3:8b<br/>Profil local (Standard)"]
    end
    CLAUDE["Claude-API<br/>Profil claude (optional)"]

    UI -- Frage --> API --> RAG
    RAG -- Frage einbetten --> EMB
    RAG -- ähnlichste Stellen --> DB
    RAG -- "Stellen + Frage" --> LLM
    RAG -. optional .-> CLAUDE
    RAG -- "nichts passt: kein Beleg" --> API
    API -- "Antwort mit [n] + Quellen" --> UI
    DOCS --> ING -- "1 Seite / Folie / Abschnitt = 1 Chunk" --> EMB -- "Vektor + Fach, Datei, Stelle" --> DB
```

So läuft eine Frage:

1. **Suche:** Die Frage wird mit bge-m3 in einen Vektor umgewandelt, PgVector liefert die ähnlichsten Stellen (Seiten, Folien, Abschnitte). Parallel sucht die Postgres-Volltextsuche nach den exakten Begriffen der Frage (englische Textkonfiguration), damit Fachwörter und Abkürzungen gefunden werden, an denen die Vektoren vorbeigehen. Beide Listen werden per Reciprocal Rank Fusion zu den besten 6 Stellen zusammengeführt. Die Wortsuche ist vorerst aus (`unirag.retrieval.hybrid: true` schaltet sie ein, `keyword-weight` gewichtet sie).
2. **Schwelle:** Ist keine Stelle ähnlich genug, antwortet die App „kein Beleg“, ohne das Sprachmodell zu fragen.
3. **Antwort:** Sonst antwortet das Modell nur aus diesen Stellen und belegt jede Aussage mit [n]. Jede Nummer verweist auf Datei und Stelle, PDFs lassen sich direkt an der Seite öffnen.

## Einmalig einrichten (Windows)

1. **Java 21** (z. B. Temurin) und **Docker Desktop** installieren.
2. **Ollama** installieren (https://ollama.com) und das Embedding-Modell laden:
   `ollama pull bge-m3`
   Nur für den komplett lokalen Modus zusätzlich: `ollama pull qwen3:8b`
3. Datenbank starten (im Ordner `uni-rag`): `docker compose up -d`

## Starten

PowerShell im Ordner `uni-rag\backend`:

```powershell
$env:UNIRAG_TOKEN = "ein-langer-zugangscode"
# Variante Claude-API:
$env:ANTHROPIC_API_KEY = "sk-ant-..."
.\mvnw.cmd spring-boot:run
# Variante komplett lokal:
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local"
```

Dann einmal die Unterlagen importieren (dauert ein paar Minuten):

```powershell
curl.exe -X POST -H "X-Access-Token: $env:UNIRAG_TOKEN" http://localhost:8080/api/ingest
```

Welche Ordner importiert werden, steht in `backend/src/main/resources/application.yml` unter `unirag.sources`.

## Benutzen

- **PC:** http://localhost:8080
- **Handy:** im gleichen WLAN `http://<IP-des-Laptops>:8080` öffnen (IP mit `ipconfig`). Beim ersten Mal den Zugangscode eingeben. Über „Zum Startbildschirm hinzufügen“ wird es eine App.
  Die Windows-Firewall fragt beim ersten Start, ob Java im privaten Netzwerk erreichbar sein darf.
- Ein Klick auf `[n]` oder eine Quelle öffnet das Original-PDF auf der richtigen Seite.

## Prüfen

```powershell
.\mvnw.cmd test                                   # schnelle Tests ohne DB/LLM
$env:UNIRAG_EVAL="true"; .\mvnw.cmd test -Dtest=RetrievalEvalTest       # Trefferquote der Suche (Hit@k, Hit@1, MRR)
$env:UNIRAG_EVAL_LLM="true"; .\mvnw.cmd test -Dtest=RetrievalEvalTest   # + Antworten/Absagen (kostet API-Aufrufe)
```

Testfragen mit erwarteten Seiten: `backend/src/test/resources/eval/questions.yml`.

## Ausbauplan

1. Sammlungen: mehrere Quellen neben dem Studium, Filter nach Sammlung in der App.
2. Lern-Skills als Markdown-Dateien: `/tutor`, `/quiz`, `/karteikarten`.
3. Chat-Verlauf.
4. Anbindung an Jarvis (REST oder MCP).
5. Zugriff von unterwegs (außerhalb WLAN, z. B. über Tailscale).
6. R/Rmd-Import.
