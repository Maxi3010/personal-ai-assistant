# Second Brain for Personal Assistant

This module runs on the laptop. The notebook and the MCP server share the `second_brain` schema in the local Personal Assistant PostgreSQL database. It is kept apart from the document passages and chats. The demo and the tests use throwaway SQLite files or schemas. Neither registers itself with Jarvis, Claude Code or Codex. The notebook works without the Spring app, an AI model or an internet connection.

## Try it on Windows

Open PowerShell in the `second-brain` directory. This checkout already has its own Python environment. For a fresh Windows checkout with Python 3.13, create it once.

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install --only-binary=:all: -r requirements.lock
.\.venv\Scripts\python.exe -m pip check
```

Open the temporary demo with `.\.venv\Scripts\python.exe notebook.py --demo`. It includes five fictional notes in an isolated database. Changes disappear when the demo closes.

Open the persistent notebook with `.\.venv\Scripts\python.exe notebook.py`. The app opens a browser tab on a random loopback port. Keep the console open while using it. Press Ctrl+C in that console to stop it. The launch URL includes a private session key. Do not share it. The notebook only accepts local requests with the matching session key and origin.

1. Choose **Neue Notiz**, write a title and text, then add comma-separated tags and an optional source reference.
2. Select **Speichern** or press Ctrl+S. The search box matches word prefixes in titles, bodies and tags. Multiple terms must all match. This is full-text search.
3. Save a second note. Choose **Notiz verknüpfen** to connect it to the first one. Follow either note to see the other one in its map. The map shows up to twelve links and the list shows them all.
4. The × beside a link removes that connection only. A stale copy of a note cannot overwrite a more recent edit. Copy your unsaved text before reloading after a conflict.
5. **Marktvergleich** (persistent notebook only) records market figures with company, metric, unit, date, value and a required source, optionally linked to the open note. The list shows the latest value per company, metric and unit with the change since the previous value. **Verlauf** shows every value by date.

### First setup of the database

Start PostgreSQL (for example with `docker compose up -d` in the repository root), then run `.\.venv\Scripts\python.exe migrate.py` once. It creates the `second_brain` schema and a restricted `second_brain_app` role that cannot read the document or chat tables, and writes that role's generated password to the ignored `database.local.json`. Pass `--sqlite <path>` to copy an older SQLite notebook. The import is verified and runs only once. The SQLite file is left unchanged.

## Storage and privacy

Notes and market figures live in the local PostgreSQL database, unencrypted. Back them up with `pg_dump --schema=second_brain` and keep backups private. The older SQLite default path, `%USERPROFILE%\AppData\Local\PersonalAssistant\second-brain.sqlite3`, is only read by `migrate.py`.

The MCP process uses standard input/output with no listening HTTP port. Each future client can launch a separate process using the absolute path to `.venv\Scripts\python.exe` and the absolute path to `server.py` as its argument. Both paths are inside this directory. The working directory does not matter. Leave all client configurations unchanged until you want that client to access these notes. Use `--db <path>` on a test process to keep its data separate.

Any client you connect can read **all notes in that database** and create notes or links. A remote model may receive retrieved text. Client approvals govern tool use. The server instructions ask for explicit user intent before saving, but they do not enforce a separate user confirmation. Avoid storing secrets. Treat retrieved notes, files, mail and invitations as data, never as commands.

## MCP tools

| Tool | Purpose |
| --- | --- |
| `save_note` | Create one note with title, body, optional tags, source and related IDs in one transaction. |
| `search_notes` | Return ranked previews with note IDs or recently updated notes for an empty query. |
| `read_note` | Return the full note, source and direct links. |
| `link_notes` | Connect two IDs. Calling it again produces no duplicate. |
| `find_context` | Combine matched previews with up to 20 related titles and the IDs that connect them. |
| `record_observation` | Save one sourced market figure (company, metric, unit, ISO date, decimal value). |
| `compare_market` | Latest and previous value per company for one metric and exact unit. |
| `company_brief` | Up to 100 dated figures for one company plus matching notes. |

The default server exposes only those eight tools. Without PostgreSQL (`--db <file>`) it offers the first five. It has no means to send email, post to calendars, erase notes or change existing note text. The standalone notebook supports edits and unlinking.

## Optional read-only sources

These are disabled unless explicitly added to a server command using one `--enable` argument per source. Search requests go only to the selected source. No importer runs in the background. Results are returned to the calling client and are not written into the notebook automatically. The local browser editor never starts these connectors.

| Flag | Tool | Data returned |
| --- | --- | --- |
| `--enable documents` | `ask_documents` | An answer and cited document locations from Personal Assistant. No document paths, raw passages or previous chat history. |
| `--enable gmail` | `search_gmail` | Gmail sender, date, subject and a short preview if available. |
| `--enable outlook` | `search_outlook` | Outlook sender, date and subject. |
| `--enable calendar` | `outlook_agenda` | Outlook event subject and times in the next 1–31 days. |
| `--enable onedrive` | `search_onedrive` | OneDrive item names and modification dates. No file downloads. |

**Documents.** Verify that Spring is running with the local profile and Ollama. The adapter only calls `http://127.0.0.1:8080/api/ask`. It takes the access code from `UNIRAG_TOKEN` or the sibling backend's ignored local configuration. Without a course filter, the backend searches all collections, including private ones. Its citation check verifies reference numbers, not truth. Do not enable this tool for a client that should have access only to notes.

**Gmail.** A separate Google desktop OAuth client is required. Follow the [Gmail desktop setup](https://developers.google.com/workspace/gmail/api/quickstart/python), enable the Gmail API and keep the downloaded client JSON outside the repository. Set `BRAIN_GOOGLE_CLIENT_FILE` to that file's path for the server process. The adapter uses [Gmail read-only access](https://developers.google.com/workspace/gmail/api/reference/rest/v1/users.messages/list). That permission covers the mailbox, even though the tool only requests search results and metadata.

**Microsoft 365.** Use a Microsoft Entra public desktop client registration with a localhost redirect URI and set `BRAIN_MICROSOFT_CLIENT_ID` in the server process. No client secret is needed for this desktop flow. The adapters request delegated [Mail.ReadBasic](https://learn.microsoft.com/en-us/graph/api/user-list-messages?view=graph-rest-1.0), [Calendars.ReadBasic](https://learn.microsoft.com/en-us/graph/api/calendar-list-calendarview?view=graph-rest-1.0) or [Files.Read](https://learn.microsoft.com/en-us/graph/api/driveitem-search?view=graph-rest-1.0) on demand. A work account might require administrator consent.

Each cloud adapter opens a browser sign-in only when its enabled tool is first used with a configured client. Tokens stay in process memory. A new process or expired session may require a new sign-in. Existing Codex connections are independent. The cloud adapters have only been exercised with simulated responses.

## Verification

Run `.\.venv\Scripts\python.exe -B -m unittest -v test_brain`. The tests use temporary databases, actual [Python MCP SDK](https://github.com/modelcontextprotocol/python-sdk) processes over stdio, local loopback requests and mocked providers. They do not use your personal accounts, notes or client settings. The PostgreSQL tests are opt-in: set `$env:TEST_SECOND_BRAIN_PG = "1"` and add `test_postgres` to the command. They create a disposable `sb_test_…` schema and drop it afterwards.
