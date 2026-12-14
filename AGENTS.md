# Personal Assistant (formerly Uni-RAG)

Notes for coding agents working on this repository. All documentation in this repo is written in English.

If `AGENTS.local.md` exists next to this file, read it too: it holds the owner's personal decisions,
paths and notes. It is ignored by Git and must never be committed.

## Goal

A personal AI assistant that runs fully local. It should:

- Keep a knowledge base over the owner's documents, grouped into collections (e.g. a degree, notes, applications), filterable by collection and course.
- Offer learning skills: `/tutor`, `/quiz`, `/flashcards` from the owner's material (skills as Markdown, idea from VakaruGIT/personal-ai).
- Chat with history as an app on phone and PC.
- Serve as a tool for other assistants (e.g. Jarvis) so questions work by voice.

Core rule: answers only from retrieved passages, with verifiable citations. If no passage fits, the answer says so clearly.

## Rules

- Personal data never goes into the repository: no documents, no real paths, no access codes, no tokens, no names of private files.
  Personal settings live in `backend/config/application-local.yml`, personal eval questions in `backend/config/eval-questions.yml` (both ignored by Git).
- Commits without Co-Authored-By / AI attribution lines.
- New code comments and docs in English; UI text is German for now.

## Architecture decisions

- Backend in Java with Spring Boot and Spring AI, vector DB PgVector (Postgres in Docker).
- Answer model local via Ollama (profile `local`, default `qwen3:8b`); profile `claude` optional.
- Embeddings local via Ollama `bge-m3` (multilingual, 1024 dimensions).
- Frontend: responsive web app (PWA) served by Spring Boot, reachable from the phone over Wi-Fi. Access via access code (`UNIRAG_TOKEN`).

## Technical findings

- Chunking: one PDF page = one chunk. Slides have little text per page, and the page is also the citation.
- Page numbers are the PDF page index. In documents with a title page the printed number is often one lower.
- Duplicates (e.g. `slides - copy.pdf`) are skipped by content hash.
- Some slides build up step by step: many near-identical pages. Maybe merge later.
- Formats: pdf (page), pptx (slide), docx/text/code (section ~1500 characters), ipynb (cells). csv, images, zip etc. are skipped.
- With `auto-course`, course = second folder level below the semester folder. Typos in folder names create duplicate courses.
- pptx/docx next to a PDF with the same name are skipped (the PDF has citable pages).
- Some PDFs contain NUL characters that PostgreSQL rejects: removed during import.
- Hybrid search: vector search + Postgres full text (configuration `english`), merged with Reciprocal Rank Fusion (k = 60). Without vector hits, only passages containing all search terms count. GIN index `vector_store_content_fts` is created on startup.
- Eval with real data (18 questions): hybrid search never beat vector search alone (Hit@1 72 % vs. 61 %), so `hybrid: false` is the default and `keyword-weight` is configurable. The eval measures Hit@k, Hit@1 and MRR.
- Chat: tables `chat` and `chat_message` are created on startup (`ChatStore`), no migration tool. Answers stream as SSE over a POST (read with fetch so the access-token header works). A stopped or failed answer is stored with `stopped = true`. Source numbers [n] always refer to the sources of the current question only.
- Collections: `collection` in every passage's metadata (backfilled to `Studium` on startup by `CollectionBackfill`; `metadata` is a `json` column, not `jsonb`). A source can be a GitHub user (`GitHubImporter`: profile + READMEs, keyed by `github_user`).
- On a 6 GB laptop GPU, qwen3:8b takes about 20–70 s per answer with `think: false`. On Windows start Ollama via the Ollama app; an `ollama serve` started from another session may not see the GPU.

## Sources

- [Spring AI – Retrieval Augmented Generation](https://docs.spring.io/spring-ai/reference/api/retrieval-augmented-generation.html)
- [Spring AI – Document ingestion](https://docs.spring.io/spring-ai/reference/api/etl-pipeline.html)
