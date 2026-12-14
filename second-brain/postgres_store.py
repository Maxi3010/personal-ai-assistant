"""PostgreSQL storage for the persistent notebook. Restricted to its own schema."""
from contextlib import contextmanager
from datetime import date
from decimal import Decimal, InvalidOperation
import json
from pathlib import Path
import re
import uuid

import psycopg
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb

from memory_store import check_id, checked, NoteError, search_words, validate_note

LOCAL_CONFIG = Path(__file__).with_name("database.local.json")


def serialize(row):
    return {k: v.isoformat() if isinstance(v, date) else str(v) if isinstance(v, Decimal) else v
            for k, v in row.items()}


class PostgresNotebook:
    def __init__(self, schema="second_brain"):
        if schema != "second_brain" and not re.fullmatch("sb_test_[a-f0-9]{16}", schema):
            raise ValueError("Invalid notebook schema.")
        self.schema = schema
        self.password = json.loads(LOCAL_CONFIG.read_text(encoding="utf-8"))["password"]

    @contextmanager
    def session(self):
        try:
            with psycopg.connect(host="127.0.0.1", dbname="unirag", port=5432, user="second_brain_app",
                                  password=self.password, connect_timeout=5, row_factory=dict_row,
                                  options=f"-c search_path={self.schema} -c timezone=UTC -c statement_timeout=15000") as db:
                yield db
        except psycopg.errors.UniqueViolation:
            raise NoteError("Für dieses Unternehmen, Datum, Maß und diese Einheit existiert bereits ein Wert.") from None
        except psycopg.Error:
            raise NoteError("Datenbankfehler. Prüfe PostgreSQL und die lokale Konfiguration.") from None

    @staticmethod
    def _full(db, note_id):
        row = db.execute("""SELECT id,title,body,tags,source,created,updated,version
                            FROM notes WHERE id=%s""", (check_id(note_id),)).fetchone()
        if not row:
            raise NoteError("Notiz nicht gefunden.")
        row["links"] = db.execute("""SELECT id,title FROM notes WHERE id IN
            (SELECT b FROM links WHERE a=%s UNION ALL SELECT a FROM links WHERE b=%s)
            ORDER BY title,id""", (note_id, note_id)).fetchall()
        return serialize(row)

    def get(self, note_id):
        with self.session() as db:
            db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            return self._full(db, note_id)

    def save(self, title, body, tags=None, source="", note_id=None, version=None, related=None):
        title, body, labels, source = validate_note(title, body, tags, source, related)
        fields = (title, body, Jsonb(labels), source)
        with self.session() as db:
            if note_id is None:
                note_id = uuid.uuid4().hex
                db.execute("INSERT INTO notes(id,title,body,tags,source) VALUES(%s,%s,%s,%s,%s)",
                           (note_id, *fields))
            else:
                if type(version) is not int or not db.execute("""UPDATE notes
                    SET title=%s,body=%s,tags=%s,source=%s,updated=now(),version=version+1
                    WHERE id=%s AND version=%s""", (*fields, check_id(note_id), version)).rowcount:
                    raise NoteError("Die Notiz wurde geändert. Bitte öffne sie erneut.")
            for other in related or []:
                self._connect(db, note_id, other)
            return self._full(db, note_id)

    @staticmethod
    def _connect(db, left, right):
        ids = sorted([check_id(left), check_id(right)])
        if left == right:
            raise NoteError("Bitte wähle eine andere Notiz.")
        if db.execute("SELECT id FROM notes WHERE id=ANY(%s)", (ids,)).rowcount != 2:
            raise NoteError("Notiz nicht gefunden.")
        return db.execute("INSERT INTO links(a,b) VALUES(%s,%s) ON CONFLICT DO NOTHING", ids).rowcount > 0

    def link(self, left, right):
        with self.session() as db:
            return {"created": self._connect(db, left, right), "left": left, "right": right}

    def unlink(self, left, right):
        with self.session() as db:
            pair = sorted([check_id(left), check_id(right)])
            return {"removed": db.execute("DELETE FROM links WHERE a=%s AND b=%s", pair).rowcount > 0}

    def search(self, query="", limit=12, offset=0):
        words = search_words(query, limit, offset)
        if words is None:
            return []
        statement = """SELECT n.id,n.title,left(n.body,180) AS preview,n.tags,n.updated,
               (SELECT count(*) FROM links WHERE a=n.id OR b=n.id) AS link_count FROM notes n """
        args = []
        if words:
            statement += """CROSS JOIN to_tsquery('simple',fold(%s)) AS q
                          WHERE search_doc @@ q ORDER BY ts_rank(search_doc,q) DESC, n.updated DESC, n.id"""
            args.append(" & ".join(word + ":*" for word in words))
        else:
            statement += "ORDER BY n.updated DESC, n.id"
        with self.session() as db:
            rows = db.execute(statement + " LIMIT %s OFFSET %s", (*args, limit, offset))
            return [serialize(row) for row in rows]

    def counts(self):
        with self.session() as db:
            return db.execute("""SELECT (SELECT count(*) FROM notes) AS notes,
                                 (SELECT count(*) FROM links) AS links""").fetchone()

    def record(self, company, metric, unit, observed_on, amount, source, note_id=None):
        company, metric = checked(company, 160), checked(metric, 120)
        unit, source = checked(unit, 48), checked(source, 600)
        try:
            day = date.fromisoformat(checked(observed_on, 10))
            if day.isoformat() != observed_on:
                raise ValueError()
            value = checked(amount, 40)
            if not re.fullmatch(r"-?\d{1,20}(\.\d{1,10})?", value):
                raise ValueError()
            amount = Decimal(value)
        except (ValueError, InvalidOperation):
            raise NoteError("Erwartet werden ein Datum (JJJJ-MM-TT) und eine Dezimalzahl.") from None
        with self.session() as db:
            if note_id:
                self._full(db, note_id)
            row = db.execute("""INSERT INTO observations(id,company,metric,unit,observed_on,amount,source,note_id)
                        VALUES(%s,%s,%s,%s,%s,%s,%s,%s) RETURNING id,company,metric,unit,observed_on,amount,source,note_id""",
                       (uuid.uuid4().hex, company, metric, unit, day, amount, source, note_id or None)).fetchone()
            return serialize(row)

    def market(self, metric="", unit="", company="", history=False):
        params = []
        conditions = []
        for column, value, size in (("metric", metric, 120), ("unit", unit, 48), ("company", company, 160)):
            value = checked(value, size, True)
            if value:
                conditions.append("unit=%s" if column == "unit" else f"lower({column})=lower(%s)")
                params.append(value)
        where = " WHERE " + " AND ".join(conditions) if conditions else ""
        query = """WITH series AS (
            SELECT id,company,metric,unit,amount,observed_on,source,note_id,
                   lag(amount) OVER seq AS previous, lag(observed_on) OVER seq AS previous_date,
                   lag(source) OVER seq AS previous_source, lead(id) OVER seq AS successor
            FROM observations""" + where + """
            WINDOW seq AS (PARTITION BY lower(company), lower(metric), unit ORDER BY observed_on)
        ) SELECT id,company,metric,unit,amount,observed_on,source,note_id,previous,previous_date,previous_source,
                 amount-previous AS difference,
                 CASE WHEN previous>0 THEN round(100*(amount-previous)/previous,2) END AS change_pct
            FROM series """ + ("" if history else "WHERE successor IS NULL ") + """
            ORDER BY observed_on DESC,metric,unit,company LIMIT 101"""
        with self.session() as db:
            rows = db.execute(query, params).fetchall()
        return {"results": [serialize(row) for row in rows[:100]], "truncated": len(rows) > 100}
