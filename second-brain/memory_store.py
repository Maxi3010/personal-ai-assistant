"""Local note storage shared by the standalone notebook and MCP over stdio."""
from contextlib import contextmanager
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import sqlite3
import sys
import uuid


def default_path():
    root = Path.home() / ("AppData/Local" if sys.platform == "win32" else ".local/share")
    return root / "PersonalAssistant" / "second-brain.sqlite3"


class NoteError(ValueError):
    """An error safe to display to the user."""


def checked(value, size, optional=False):
    if not isinstance(value, str) or "\x00" in value or len(value) > size:
        raise NoteError(f"Ungültiger Text. Maximal {size} Zeichen.")
    value = value.strip()
    if not optional and not value:
        raise NoteError("Bitte fülle Titel und Text aus.")
    return value


def check_id(value):
    if not isinstance(value, str) or not re.fullmatch("[0-9a-f]{32}", value):
        raise NoteError("Ungültige Notiz-ID.")
    return value


def timestamp():
    return datetime.now(timezone.utc).isoformat(timespec="microseconds")


def validate_note(title, body, tags, source, related):
    title, body, source = checked(title, 160), checked(body, 20000), checked(source, 300, True)
    if tags is None:
        tags = []
    if not isinstance(tags, list) or len(tags) > 20:
        raise NoteError("Maximal 20 Schlagwörter.")
    labels = list(dict.fromkeys(checked(t, 48).casefold() for t in tags))
    if any("," in t for t in labels):
        raise NoteError("Trenne Schlagwörter mit einem Komma.")
    if related is not None and (not isinstance(related, list) or len(related) > 50):
        raise NoteError("Maximal 50 Verknüpfungen pro Aufruf.")
    return title, body, labels, source


def search_words(query, limit, offset):
    query = checked(query, 256, True)
    if type(limit) is not int or not 1 <= limit <= 50 or type(offset) is not int or offset < 0:
        raise NoteError("Ungültige Seitengröße oder Position.")
    words = re.findall(r"[^\W_]+", query)
    if query and not words:
        return None
    return words


class Notebook:
    """Explicit SQLite sandbox for demos and compatibility tests only."""
    def __init__(self, path):
        self.path = Path(path).expanduser().resolve()
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with self.session() as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript("""
                CREATE TABLE IF NOT EXISTS notes(
                    id TEXT PRIMARY KEY, title TEXT NOT NULL, body TEXT NOT NULL,
                    tags TEXT NOT NULL, source TEXT NOT NULL, created TEXT NOT NULL,
                    updated TEXT NOT NULL, version INTEGER NOT NULL DEFAULT 1
                );
                CREATE INDEX IF NOT EXISTS recent ON notes(updated DESC);
                CREATE VIRTUAL TABLE IF NOT EXISTS note_index USING fts5(
                    title, body, tags, tokenize='unicode61 remove_diacritics 2'
                );
                CREATE TABLE IF NOT EXISTS links(
                    a TEXT NOT NULL REFERENCES notes(id), b TEXT NOT NULL REFERENCES notes(id),
                    PRIMARY KEY(a,b), CHECK(a < b)
                );
                CREATE INDEX IF NOT EXISTS reverse_link ON links(b);
            """)

    @contextmanager
    def session(self, *, write=False):
        db = sqlite3.connect(self.path, timeout=8)
        db.row_factory = sqlite3.Row
        try:
            db.execute("PRAGMA foreign_keys=ON")
            if write:
                db.execute("BEGIN IMMEDIATE")
            with db:
                yield db
        finally:
            db.close()

    @staticmethod
    def _row(db, note_id):
        row = db.execute("SELECT * FROM notes WHERE id=?", (check_id(note_id),)).fetchone()
        if not row:
            raise NoteError("Notiz nicht gefunden.")
        return row

    @staticmethod
    def _full(db, note_id):
        data = dict(Notebook._row(db, note_id))
        data["tags"] = json.loads(data["tags"])
        data["links"] = [dict(x) for x in db.execute("""
            SELECT id,title FROM notes WHERE id IN (
              SELECT b FROM links WHERE a=? UNION ALL SELECT a FROM links WHERE b=?
            ) ORDER BY title,id
        """, (note_id, note_id))]
        return data

    def get(self, note_id):
        with self.session() as db:
            db.execute("BEGIN")
            return self._full(db, note_id)

    def save(self, title, body, tags=None, source="", note_id=None, version=None, related=None):
        title, body, labels, source = validate_note(title, body, tags, source, related)
        values = (title, body, json.dumps(labels, ensure_ascii=False), source)
        with self.session(write=True) as db:
            now = timestamp()
            if note_id is None:
                note_id = uuid.uuid4().hex
                db.execute("INSERT INTO notes(id,title,body,tags,source,created,updated) VALUES(?,?,?,?,?,?,?)",
                           (note_id, *values, now, now))
            else:
                current = self._row(db, note_id)
                if type(version) is not int or current["version"] != version:
                    raise NoteError("Die Notiz wurde geändert. Bitte öffne sie erneut.")
                db.execute("UPDATE notes SET title=?,body=?,tags=?,source=?,updated=?,version=version+1 WHERE id=?",
                           (*values, now, note_id))
                db.execute("DELETE FROM note_index WHERE rowid=(SELECT rowid FROM notes WHERE id=?)", (note_id,))
            db.execute("INSERT INTO note_index(rowid,title,body,tags) SELECT rowid,title,body,? FROM notes WHERE id=?",
                       (" ".join(labels), note_id))
            for other in related or []:
                self._connect(db, note_id, other)
            return self._full(db, note_id)

    @staticmethod
    def _connect(db, left, right):
        if left == right:
            raise NoteError("Bitte wähle eine andere Notiz.")
        Notebook._row(db, left)
        Notebook._row(db, right)
        return db.execute("INSERT OR IGNORE INTO links(a,b) VALUES(?,?)", sorted([left, right])).rowcount > 0

    def link(self, left, right):
        with self.session(write=True) as db:
            return {"created": self._connect(db, left, right), "left": left, "right": right}

    def unlink(self, left, right):
        with self.session(write=True) as db:
            pair = sorted([check_id(left), check_id(right)])
            return {"removed": db.execute("DELETE FROM links WHERE a=? AND b=?", pair).rowcount > 0}

    def search(self, query="", limit=12, offset=0):
        words = search_words(query, limit, offset)
        if words is None:
            return []
        sql = """SELECT n.id,n.title,substr(n.body,1,180) AS preview,n.tags,n.updated,
                 (SELECT count(*) FROM links WHERE a=n.id OR b=n.id) AS link_count
                 FROM notes n """
        args = []
        if words:
            sql += """JOIN note_index ON n.rowid=note_index.rowid WHERE note_index MATCH ?
                      ORDER BY bm25(note_index, 6, 1, 4), n.updated DESC, n.id"""
            args.append(" AND ".join('"' + word + '"*' for word in words))
        else:
            sql += "ORDER BY n.updated DESC, n.id"
        with self.session() as db:
            return [dict(row) | {"tags": json.loads(row["tags"])}
                    for row in db.execute(sql + " LIMIT ? OFFSET ?", (*args, limit, offset))]

    def counts(self):
        with self.session() as db:
            return dict(db.execute("""SELECT (SELECT count(*) FROM notes) AS notes,
                                      (SELECT count(*) FROM links) AS links""").fetchone())
