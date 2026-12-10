# Uni-RAG

Fragen an die eigenen Studienunterlagen stellen, Antworten mit Dokument und Seite. Läuft am PC und im Handy-Browser (als App installierbar).

```
 Handy / PC (Browser, PWA)
          │  HTTPS/HTTP im WLAN, Zugangscode
          ▼
 Spring Boot (backend/) ── /api/ask ──► RagService
          │                               │ 1. Suche: Top-6 Seiten (PgVector)
          │                               │ 2. Keine Seite ähnlich genug → "kein Beleg", kein LLM-Aufruf
          │                               │ 3. Sonst: LLM antwortet nur aus den Seiten, mit [n]-Zitaten
          ▼                               ▼
 IngestionService (/api/ingest)     Antwortmodell: Claude-API (Profil claude) oder Ollama (Profil local)
   PDF → 1 Seite = 1 Chunk → Embedding (Ollama bge-m3, lokal) → PgVector (Docker)
```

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
$env:UNIRAG_EVAL="true"; .\mvnw.cmd test -Dtest=RetrievalEvalTest       # Trefferquote der Suche
$env:UNIRAG_EVAL_LLM="true"; .\mvnw.cmd test -Dtest=RetrievalEvalTest   # + Antworten/Absagen (kostet API-Aufrufe)
```

Testfragen mit erwarteten Seiten: `backend/src/test/resources/eval/questions.yml`.

## Noch nicht drin

pptx/ipynb/R-Import, Chat-Verlauf, Zugriff von unterwegs (außerhalb WLAN, z. B. über Tailscale), Hybrid-Suche mit Stichworten.
