"""Install the private schema and copy an existing SQLite notebook exactly once."""
import argparse
from datetime import datetime
import hashlib
import json
from pathlib import Path
import secrets
import sqlite3

import psycopg
from psycopg import sql
from psycopg.types.json import Jsonb
import yaml

from memory_store import default_path
from postgres_store import LOCAL_CONFIG, PostgresNotebook

HERE = Path(__file__).resolve().parent
SCHEMA = "second_brain"
ROLE = "second_brain_app"


def admin_connection():
    config = HERE.parent / "backend/src/main/resources/application.yml"
    source = next(yaml.safe_load_all(config.read_text(encoding="utf-8-sig")))["spring"]["datasource"]
    if source["url"] != "jdbc:postgresql://localhost:5432/unirag":
        raise RuntimeError("Only the expected local Personal Assistant database is supported.")
    return psycopg.connect(host="127.0.0.1", dbname="unirag", port=5432, connect_timeout=6,
                           user=source["username"], password=source["password"],
                           options="-c search_path=pg_catalog -c statement_timeout=60000")


def snapshot(path):
    if not path.is_file():
        return [], []
    source = sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        source.execute("PRAGMA query_only=ON")
        source.execute("BEGIN")
        if source.execute("PRAGMA quick_check").fetchall() != [("ok",)] or source.execute("PRAGMA foreign_key_check").fetchall():
            raise ValueError("Check the SQLite file before import.")
        notes = source.execute("SELECT id,title,body,tags,source,created,updated,version FROM notes ORDER BY id").fetchall()
        links = source.execute("SELECT a,b FROM links ORDER BY a,b").fetchall()
        return notes, links
    finally:
        source.close()


def install_schema(db, schema):
    name = sql.Identifier(schema)
    db.execute(sql.SQL("CREATE SCHEMA {}").format(name))
    db.execute(sql.SQL("SET LOCAL search_path TO {}").format(name))
    db.execute((HERE / "schema.sql").read_text(encoding="utf-8-sig"))


def import_snapshot(db, rows):
    notes, links = rows
    if not notes and not links:
        return "No SQLite rows to import"
    fingerprint = hashlib.sha256(json.dumps(rows, separators=(",", ":")).encode()).hexdigest()
    db.execute("LOCK TABLE notes, links IN SHARE ROW EXCLUSIVE MODE")
    if db.execute("SELECT 1 FROM imports WHERE fingerprint=%s", (fingerprint,)).fetchone():
        return "This snapshot has already been imported"
    if db.execute("SELECT EXISTS(SELECT 1 FROM notes)").fetchone()[0]:
        raise ValueError("PostgreSQL already contains notes. Refusing to merge or overwrite.")
    normalized = [(i, t, b, json.loads(tags), source, datetime.fromisoformat(c), datetime.fromisoformat(u), v)
                  for i, t, b, tags, source, c, u, v in notes]
    for i, t, b, tags, source, c, u, v in normalized:
        if c.tzinfo is None or u.tzinfo is None:
            raise ValueError("Timestamps must include their timezone.")
        db.execute("""INSERT INTO notes(id,title,body,tags,source,created,updated,version)
                      VALUES(%s,%s,%s,%s,%s,%s,%s,%s)""", (i, t, b, Jsonb(tags), source, c, u, v))
    with db.cursor() as cur:
        cur.executemany("INSERT INTO links(a,b) VALUES(%s,%s)", links)
    after = db.execute("SELECT id,title,body,tags,source,created,updated,version FROM notes ORDER BY id").fetchall()
    if after != normalized or db.execute("SELECT a,b FROM links ORDER BY a,b").fetchall() != links:
        raise RuntimeError("Verification failed. Rolling back import.")
    db.execute("INSERT INTO imports(fingerprint,notes_count,links_count) VALUES (%s,%s,%s)",
               (fingerprint, len(notes), len(links)))
    return f"Verified {len(notes)} notes and {len(links)} links"


def migrate(path):
    rows = snapshot(path)
    created_config = False
    try:
        with admin_connection() as db:
            db.execute("SELECT pg_advisory_xact_lock(hashtext('personal-assistant.second-brain.install'))")
            role = db.execute("SELECT 1 FROM pg_roles WHERE rolname=%s", (ROLE,)).fetchone()
            schema = db.execute("SELECT 1 FROM pg_namespace WHERE nspname=%s", (SCHEMA,)).fetchone()
            if role and schema and LOCAL_CONFIG.exists():
                db.execute("SET LOCAL search_path TO second_brain")
                PostgresNotebook().counts()
            elif role or schema or LOCAL_CONFIG.exists():
                raise RuntimeError("Inconsistent installation. No existing role, schema or file was replaced.")
            else:
                password = secrets.token_urlsafe(36)
                db.execute(sql.SQL("CREATE ROLE second_brain_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT PASSWORD {}")
                           .format(sql.Literal(password)))
                install_schema(db, SCHEMA)
                db.execute("REVOKE ALL ON SCHEMA second_brain FROM PUBLIC")
                db.execute("GRANT USAGE ON SCHEMA second_brain TO second_brain_app")
                db.execute("GRANT SELECT, INSERT ON notes, observations TO second_brain_app")
                db.execute("GRANT UPDATE(title,body,tags,source,updated,version) ON notes TO second_brain_app")
                db.execute("GRANT SELECT, INSERT, DELETE ON links TO second_brain_app")
                if db.execute("""SELECT bool_or(has_table_privilege('second_brain_app',oid,'SELECT'))
                                 FROM pg_class WHERE relnamespace='public'::regnamespace
                                 AND relname IN ('vector_store','chat','chat_message')""").fetchone()[0]:
                    raise RuntimeError("The runtime role inherited unexpected access to personal data.")
                with LOCAL_CONFIG.open("x", encoding="utf-8") as file:
                    created_config = True
                    file.write(json.dumps({"password": password}) + "\n")
            result = import_snapshot(db, rows)
    except Exception:
        if created_config:
            LOCAL_CONFIG.unlink(missing_ok=True)
        raise
    print(result)
    print("PostgreSQL", PostgresNotebook().counts())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sqlite", type=Path, help="Explicit source database to read without modifying it")
    args = parser.parse_args()
    if args.sqlite and not args.sqlite.is_file():
        parser.error("SQLite file not found.")
    migrate(args.sqlite or default_path())
