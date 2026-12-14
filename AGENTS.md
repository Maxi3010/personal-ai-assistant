# Personal Assistant (formerly Uni-RAG)

All documentation in this repo is written in English (decided 2026-12-14). Talk to Maximilian in German.

## Goal

Maximilian's personal AI assistant, fully local. It should:

- Keep a knowledge base over his own documents: the degree is the first collection, more follow (e.g. notes, applications, contracts), filterable by collection.
- Offer learning skills: `/tutor`, `/quiz`, `/flashcards` from his own material (model: VakaruGIT/personal-ai, skills as Markdown).
- Chat with history as an app on phone and PC.
- Later serve as a tool for Jarvis (github.com/Maxi3010/jarvis), so questions work by voice.
- Be at least as good as VakaruGIT/personal-ai (roadmap in README).

Core rule stays: answers only from retrieved passages, with verifiable citations. If no passage fits, the answer says so clearly.

## Confirmed decisions

- 2026-12-10: Build an app with a frontend for phone and PC. RAG and an LLM run in the backend.
- 2026-12-10: Maximilian approved starting the implementation.
- 2026-12-10: Backend in Java with Spring Boot and Spring AI, vector DB PgVector.
- 2026-12-10: Answer model fully local (Ollama qwen3:8b, profile local).
- 2026-12-11: Scope: the whole bachelor's degree (all semesters, thesis). Not: internship (applications) and transcripts (grades).
- 2026-12-11: GitHub repo stays private. Commits without Co-Authored-By / Claude lines.
- 2026-12-14: New goal: personal AI assistant instead of only university search (scope above). Name “Personal Assistant”, repo becomes Maxi3010/personal-assistant. Jarvis integration later. Code names (`unirag`, `UNIRAG_TOKEN`) stay for now.
- 2026-12-14: Documentation in English.

## Provisional (Claude's proposal, not yet confirmed)

- Embeddings local via Ollama `bge-m3`.
- Frontend: responsive web app (PWA) served by Spring Boot, reachable and installable on the phone over Wi-Fi. Access via access code (`UNIRAG_TOKEN`).

## Technical findings

- Chunking: one PDF page = one chunk. Slides have little text per page, and the page is also the citation.
- Page numbers are the PDF page index. In the thesis the printed page number is usually one lower.
- Duplicates like `clustering - Kopie.pdf` are skipped by content hash.
- Some slides build up step by step (e.g. `Feature selection.pdf`): many near-identical pages. Maybe merge later.
- `Feature selection.pdf` comes from Heriot-Watt University (third-party material): keep it out of any public demo.
- Formats: pdf (page), pptx (slide), docx/text/code (section ~1500 characters), ipynb (cells). csv, images, zip etc. are skipped.
- Course = second folder level below the semester folder. Typos in folder names create duplicate courses (e.g. “Algorithmn and Data Structure” / “Algorthmns and Data Structures”).
- pptx/docx next to a PDF with the same name are skipped (the PDF has citable pages).
- Some PDFs contain NUL characters that PostgreSQL rejects: removed during import.
- Own paths, sources and access code live in `backend/config/application-local.yml` (not in the repo).
- 2026-12-13 Hybrid search: vector search + Postgres full text (configuration `english`, at Maximilian's request), merged with Reciprocal Rank Fusion (k = 60). Without vector hits, only passages containing all search terms count. GIN index `vector_store_content_fts` is created on startup, no reimport needed. Idea from VakaruGIT/personal-ai.
- 2026-12-14 Eval with real data: Hit@k 100 % with and without hybrid, but hybrid (weight 1) pulled off-topic pages up (e.g. Labor-v1.3 (5).pdf, the thesis table of contents). So `hybrid: false` is the default and `keyword-weight` is configurable; the eval now also measures Hit@1 and MRR.
- 2026-12-14 Chat: tables `chat` and `chat_message` are created on startup (`ChatStore`), no migration tool. Answers stream as SSE over a POST (read with fetch so the access-token header works). A stopped or failed answer is stored with `stopped = true`. Source numbers [n] always refer to the sources of the current question only. New code comments and docs in English; UI text stays German.
- 2026-12-14 Collections: `collection` in every passage's metadata (backfilled to `Studium` on startup by `CollectionBackfill`). Collection “Über mich” = applications (Internship folder), transcripts and GitHub (profile + READMEs via `GitHubImporter`, keyed by `github_user`). Personal data never goes into the repo, only into the local database and the gitignored local config.
- With GPU (RTX 3060, 6 GB) about 20–70 s per answer; qwen3 with `think: false`. Start the Ollama server via the Ollama app, not with `ollama serve` from a session (that one did not see the GPU).

## Discussed status (original)

- First demo question: “Wie habe ich in meiner Bachelorarbeit geprüft, ob die SHAP-Rangfolge stabil bleibt?” The answer should name document and page (evidence: PDF pages 40–41 method, 47–50 results).
- Also test questions without evidence in the demo. The private collection can stay local. A public demo uses only own or approved examples.

## Sources

- [Spring AI – Retrieval Augmented Generation](https://docs.spring.io/spring-ai/reference/api/retrieval-augmented-generation.html)
- [Spring AI – Document ingestion](https://docs.spring.io/spring-ai/reference/api/etl-pipeline.html)
