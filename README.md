# Personal Assistant

A personal AI assistant that runs fully local on your own laptop. It knows your documents and answers with the document and page as evidence. Works on the PC and in the phone browser (installable as an app). No cloud, no account: your documents, chats and vectors stay in a database on your machine.

> Your documents are never part of this repository. You point the app at your own folders in a local config file that Git ignores.

**What it is meant to do:**

- **Knowledge base over your own documents:** grouped into collections (e.g. a university degree, notes, applications, contracts), filterable by collection and course.
- **Learning skills:** `/tutor` explains a topic, `/quiz` and `/flashcards` test you on your own material.
- **Chat with history** on phone and PC, answer model running locally in Ollama.
- **Tool for [Jarvis](https://github.com/Maxi3010/jarvis):** ask by voice later on.

What works today: the knowledge base over your documents (it started as “Uni-RAG” over a degree), collections (e.g. “About me” with applications, certificates and GitHub) and chats with history. That is why configuration keys and environment variables are still called `unirag` / `UNIRAG_TOKEN`.

```mermaid
flowchart LR
    subgraph Laptop["Your laptop"]
        direction LR
        UI["Phone / PC<br/>web app (PWA)"]
        API["Spring Boot<br/>/api/ask · access code"]
        RAG["RagService<br/>vector search (+ keyword search) · top 6"]
        ING["IngestionService<br/>/api/ingest"]
        DOCS[("Documents<br/>PDF · pptx · docx · ipynb · code")]
        EMB["Ollama · bge-m3<br/>text → vector"]
        DB[("PgVector<br/>Docker")]
        LLM["Ollama · qwen3:8b<br/>profile local (default)"]
    end
    CLAUDE["Claude API<br/>profile claude (optional)"]

    UI -- question --> API --> RAG
    RAG -- embed question --> EMB
    RAG -- most similar passages --> DB
    RAG -- "passages + question" --> LLM
    RAG -. optional .-> CLAUDE
    RAG -- "nothing fits: no evidence" --> API
    API -- "answer with [n] + sources" --> UI
    DOCS --> ING -- "1 page / slide / section = 1 chunk" --> EMB -- "vector + course, file, location" --> DB
```

How a question is answered:

1. **Search:** bge-m3 turns the question into a vector and PgVector returns the most similar passages (pages, slides, sections). In parallel, Postgres full-text search looks for the exact terms of the question (English text configuration), so technical terms and abbreviations that vectors miss are still found. Both lists are merged with Reciprocal Rank Fusion into the best 6 passages. Keyword search is off for now (`unirag.retrieval.hybrid: true` turns it on, `keyword-weight` sets its weight).
2. **Threshold:** if no passage is similar enough, the app answers “no evidence” without asking the language model.
3. **Answer:** otherwise the model answers only from these passages and backs every statement with [n]. Each number points to a file and location; PDFs open directly at the page.

## Build your own

1. Clone this repository.
2. Copy `backend/config/application-local.example.yml` to `backend/config/application-local.yml` and set your access code, your documents folder and your sources (collections, courses, optional GitHub user). This file is ignored by Git.
3. Follow the setup below, start the app and run the import once.
4. Optional: put your own test questions into `backend/config/eval-questions.yml` to measure search quality.

## One-time setup (Windows)

1. Install **Java 21** (e.g. Temurin) and **Docker Desktop**.
2. Install **Ollama** (https://ollama.com) and pull the embedding model:
   `ollama pull bge-m3`
   For the fully local mode also: `ollama pull qwen3:8b`
3. Start the database (in the repo folder): `docker compose up -d`

## Run

PowerShell in the `backend` folder:

```powershell
$env:UNIRAG_TOKEN = "a-long-access-code"
# Claude API variant:
$env:ANTHROPIC_API_KEY = "sk-ant-..."
.\mvnw.cmd spring-boot:run
# Fully local variant:
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.profiles=local"
```

Then import the documents once (takes a few minutes):

```powershell
curl.exe -X POST -H "X-Access-Token: $env:UNIRAG_TOKEN" http://localhost:8080/api/ingest
```

To import only one collection (e.g. after adding new sources): `.../api/ingest?collection=About%20me`.

Which folders are imported is set under `unirag.sources` (template: `backend/config/application-local.example.yml`). Each source belongs to a **collection** (default `Studium`); a source can also be a **GitHub user** (`github: <user>`): then the profile and the README of every own repository are imported, no code. With `GITHUB_TOKEN` set, private repositories are included. Passages imported before collections existed are put into `Studium` on startup, no reimport needed.

## Use

- **PC:** http://localhost:8080
- **Phone:** on the same Wi-Fi open `http://<laptop-IP>:8080` (find the IP with `ipconfig`). Enter the access code the first time. “Add to Home Screen” turns it into an app.
  On first start, Windows Firewall asks whether Java may be reachable on the private network.
- Clicking `[n]` or a source opens the original PDF at the right page.
- **Chats:** ☰ opens the chat list (new, open, rename, delete). Chats are stored in Postgres, so they are the same on phone and PC. Follow-up questions see the earlier conversation (`unirag.chat.history-chars`, default 6000 characters). The answer appears word by word; ■ stops it and keeps what was written so far. “↻ neu antworten” regenerates the last answer, ✎ on a question edits it and drops everything after it. The filter (all, one collection, or one course) belongs to the chat. GitHub sources link to the repository.
- If a follow-up alone finds no passage (e.g. “explain that more simply”), the search is repeated with the previous question added.

### Chat API

| Method | Path | |
| --- | --- | --- |
| GET | `/api/chats` | list, newest first |
| GET | `/api/collections` | collections with their courses |
| POST | `/api/chats` | new chat, body `{"collection": null, "course": null}` |
| GET | `/api/chats/{id}` | chat with messages |
| PATCH | `/api/chats/{id}` | rename / change filter, body `{"title": "...", "collection": null, "course": null}` |
| DELETE | `/api/chats/{id}` | delete with messages |
| POST | `/api/chats/{id}/send` | body `{"question": "...", "replaceFrom": null}`; answer as Server-Sent Events `started`, `sources`, `token`…, then `done` or `error`. Closing the connection stops the answer. |

`POST /api/ask` (single question, no history) still exists for scripts and the eval.

## Test

```powershell
.\mvnw.cmd test                                   # fast tests without DB/LLM
$env:UNIRAG_EVAL="true"; .\mvnw.cmd test -Dtest=RetrievalEvalTest       # search quality (Hit@k, Hit@1, MRR)
$env:UNIRAG_EVAL_LLM="true"; .\mvnw.cmd test -Dtest=RetrievalEvalTest   # + answers/refusals (calls the model)
```

Test questions with expected pages: put your own into `backend/config/eval-questions.yml` (ignored by Git, format: `backend/src/test/resources/eval/questions.example.yml`).

## Roadmap

Goal: at least as capable as [personal-ai](https://github.com/VakaruGIT/personal-ai), then beyond it.

1. ~~Real chat with history: follow-up questions, streaming, stop, regenerate, edit question.~~ Done 2026-12-14.
2. Skills as Markdown files: `/tutor`, `/quiz`, `/flashcards`, plus the Fabric prompts; a skill can set model, temperature and collections.
3. Library: ~~collections and filter~~ (done 2026-12-14), ~~GitHub import~~ (done), upload in the app, tags, reindex, progress bar, Markdown notes, LinkedIn profile PDF.
4. Settings page: system prompt, model, temperature, search settings.
5. Search chats and export them as Markdown.
6. Beyond: Jarvis integration (REST or MCP), access on the go via Tailscale, memory of facts about the user.

## License

[MIT](LICENSE)
