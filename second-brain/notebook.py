"""Standalone, loopback-only notebook. Does not start an AI client or expose the MCP transport."""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import tempfile
import webbrowser

from memory_store import Notebook, NoteError

ASSETS = {"/": ("index.html", "text/html"), "/style.css": ("style.css", "text/css"),
          "/notebook.js": ("notebook.js", "text/javascript")}


def dispatch(book, route, data):
    if hasattr(book, "market"):
        if route == "/market":
            return book.market(data.get("metric", ""), data.get("unit", ""), data.get("company", ""),
                               data.get("history") is True)
        if route == "/record":
            return book.record(data.get("company"), data.get("metric"), data.get("unit"), data.get("observed_on"),
                               data.get("amount"), data.get("source"), data.get("note_id"))
    if route == "/search":
        return {"items": book.search(data.get("query", ""), 30, data.get("offset", 0)), **book.counts()}
    if route == "/note":
        return book.get(data.get("id"))
    if route == "/save":
        return book.save(data.get("title"), data.get("body"), data.get("tags"), data.get("source", ""),
                         data.get("id"), data.get("version"))
    if route == "/link":
        return book.link(data.get("id"), data.get("other"))
    if route == "/unlink":
        return book.unlink(data.get("id"), data.get("other"))
    raise NoteError("Unbekannte Aktion.")


def create_server(book, demo=False):
    key = secrets.token_urlsafe(32)

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def send(self, code, body, mime="application/json"):
            if not isinstance(body, bytes):
                body = json.dumps(body, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", mime + "; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Security-Policy", "default-src 'self'; base-uri 'none'; "
                             "frame-ancestors 'none'; object-src 'none'; form-action 'none'")
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.headers.get("Host") != host or self.path not in ASSETS:
                return self.send(404, {})
            file, mime = ASSETS[self.path]
            self.send(200, (Path(__file__).parent / "web" / file).read_bytes(), mime)

        def do_POST(self):
            if (self.headers.get("Host") != host or self.headers.get("Origin") != origin or
                    not secrets.compare_digest(self.headers.get("X-Notebook-Key", "").encode(), key.encode())):
                return self.send(403, {"error": "Öffne das Notizbuch über den lokalen Starter."})
            try:
                length = int(self.headers.get("Content-Length", 0))
                if not 0 < length <= 128000 or self.headers.get_content_type() != "application/json":
                    return self.send(400, {})
                data = json.loads(self.rfile.read(length))
                if not isinstance(data, dict):
                    return self.send(400, {})
                result = dispatch(book, self.path, data)
                self.send(200, result | {"demo": demo})
            except NoteError as error:
                self.send(400, {"error": str(error)})
            except (TypeError, ValueError):
                self.send(400, {"error": "Ungültige Eingabe."})
            except Exception:
                self.send(500, {"error": "Notizbuch nicht verfügbar."})

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    host = f"127.0.0.1:{server.server_port}"
    origin = "http://" + host
    return server, origin + "/#" + key


def examples(book):
    topic = book.save("Jarvis als Lernpartner", "Nach einer Lerneinheit die wichtigste Erkenntnis festhalten.\n\n"
                      "Jarvis soll mir bei der nächsten Sitzung eine Rückfrage stellen und die passende Quelle zeigen.",
                      ["Jarvis", "Lernen"], "Projektidee")
    book.save("Vom Gespräch zur Notiz", "Erst die Formulierung prüfen, dann per Sprachbefehl speichern.",
              ["Sprache"], related=[topic["id"]])
    book.save("Wiederholung planen", "Neue Begriffe nach einem Tag und nach einer Woche noch einmal abrufen.",
              ["Lernen"], related=[topic["id"]])
    book.save("Belege im Blick", "Zu jeder Erklärung die Dokumentseite für später aufheben.",
              ["Quellen"], related=[topic["id"]])
    book.save("Morgenüberblick", "Ideen für den Start in den Tag sammeln.", ["Routine"])
    # Make the example with three neighbors the most recently edited note.
    book.save(topic["title"], topic["body"], topic["tags"], topic["source"], topic["id"], topic["version"])


def serve(book, demo):
    if demo:
        examples(book)
    server, url = create_server(book, demo)
    print("Second Brain · " + ("Demo mit flüchtigen Daten" if demo else "Lokales Notizbuch"))
    print("Zum Beenden Strg+C drücken. Falls sich der Browser nicht öffnet, nutze diesen privaten Link:")
    print(url, flush=True)
    with server:
        webbrowser.open(url)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--demo", action="store_true", help="Use an isolated temporary database with synthetic notes")
    args = parser.parse_args()
    if args.demo:
        with tempfile.TemporaryDirectory() as folder:
            serve(Notebook(Path(folder) / "demo.sqlite3"), True)
    else:
        from postgres_store import PostgresNotebook
        book = PostgresNotebook()
        book.counts()
        serve(book, False)
