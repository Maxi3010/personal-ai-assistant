"""Live integration tests in a unique, disposable schema. Explicit opt-in only."""
import asyncio
import hashlib
import os
from pathlib import Path
import tempfile
import unittest
import uuid

from mcp import Client
from psycopg import sql

from memory_store import Notebook, NoteError
from migrate import admin_connection, install_schema, import_snapshot, snapshot
from postgres_store import PostgresNotebook
from server import build_server
from test_brain import StorageTests


@unittest.skipUnless(os.environ.get("TEST_SECOND_BRAIN_PG") == "1", "requires a local database")
class PostgresTests(unittest.TestCase):
    def setUp(self):
        self.schema = "sb_test_" + uuid.uuid4().hex[:16]
        with admin_connection() as db:
            install_schema(db, self.schema)
            db.execute(sql.SQL("GRANT USAGE ON SCHEMA {} TO second_brain_app").format(sql.Identifier(self.schema)))
            db.execute("GRANT SELECT, INSERT ON notes, observations TO second_brain_app")
            db.execute("GRANT UPDATE(title,body,tags,source,updated,version) ON notes TO second_brain_app")
            db.execute("GRANT SELECT, INSERT, DELETE ON links TO second_brain_app")
        self.addCleanup(self.cleanup_schema)
        self.book = PostgresNotebook(self.schema)

    def cleanup_schema(self):
        self.assertRegex(self.schema, "^sb_test_[a-f0-9]{16}$")
        with admin_connection() as db:
            db.execute(sql.SQL("DROP SCHEMA {} CASCADE").format(sql.Identifier(self.schema)))

    test_competing_links = StorageTests.test_competing_links
    test_edit = StorageTests.test_edit_preserves_links_and_replaces_index
    test_bounds = StorageTests.test_bounds
    test_transaction = StorageTests.test_atomic_save
    test_web_guard = StorageTests.test_notebook_requires_secret_and_origin

    def test_import(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "old.sqlite3"
            old = Notebook(path)
            a = old.save("Übung", "SQL-Schulung", ["Wissen"], "Handbuch, S. 2")
            b = old.save("B", "Notiz", related=[a["id"]])
            digest = hashlib.sha256(path.read_bytes()).digest()
            for report in ("Verified", "already"):
                with admin_connection() as db:
                    db.execute(sql.SQL("SET LOCAL search_path TO {}").format(sql.Identifier(self.schema)))
                    self.assertIn(report, import_snapshot(db, snapshot(path)))
            self.assertEqual(self.book.get(a["id"]), old.get(a["id"]))
            self.assertEqual(self.book.get(b["id"]), old.get(b["id"]))
            self.assertEqual(digest, hashlib.sha256(path.read_bytes()).digest())
            self.assertEqual(self.book.search("ubu wiss schulu")[0]["id"], a["id"])
            self.assertFalse(self.book.search("***?"))
            self.assertFalse(self.book.search("x' OR 1 = 1"))

    def test_separation_and_default_schema(self):
        with PostgresNotebook().session() as db:
            self.assertEqual(db.execute("SELECT current_schema AS s").fetchone()["s"], "second_brain")
            for table in ("public.chat", "public.chat_message", "public.vector_store"):
                for privilege in ("SELECT", "INSERT", "UPDATE", "DELETE"):
                    self.assertFalse(db.execute("SELECT has_table_privilege(%s,%s) AS ok",
                                                 (table, privilege)).fetchone()["ok"])
            self.assertFalse(db.execute("SELECT rolsuper FROM pg_roles WHERE rolname=current_user").fetchone()["rolsuper"])

    def test_market(self):
        a = self.book.save("Beispiel", "Quelle")
        self.book.record("Nord", "Preis", "EUR", "2026-01-01", "80", "Katalog", a["id"])
        self.book.record("Nord", "Preis", "USD", "2026-01-03", "300", "Katalog")
        self.book.record("nord", "Preis", "EUR", "2026-01-02", "100", "Homepage")
        self.book.record("Süd", "Preis", "EUR", "2026-01-01", "0", "Info")
        self.book.record("Süd", "Preis", "EUR", "2026-01-02", "25", "Info")
        rows = self.book.market("preis", "EUR")["results"]
        self.assertEqual(len(rows), 2)
        north = next(r for r in rows if r["company"] == "nord")
        self.assertEqual((north["change_pct"], north["previous_source"]), ("25.00", "Katalog"))
        self.assertIsNone(next(r for r in rows if r["company"] == "Süd")["change_pct"])
        self.assertEqual(len(self.book.market(company="Nord", history=True)["results"]), 3)
        with self.assertRaises(NoteError):
            self.book.record("Nord", "Preis", "EUR", "2026-01-02", "0", "Duplikat")
        with self.assertRaises(NoteError):
            self.book.record("A", "B", "C", "2026-02-31", "10", "")
        self.assertEqual(self.book.counts()["notes"], 1)

    def test_market_protocol(self):
        async def run():
            async with Client(build_server(self.book)) as client:
                result = await client.call_tool("record_observation", {
                    "company": "Test", "metric": "Preis", "amount": "21.30", "unit": "EUR",
                    "observed_on": "2026-10-12", "source": "Katalog"})
                self.assertFalse(result.is_error)
                for tool, args in [("company_brief", {"company": "Test"}),
                                   ("compare_market", {"metric": "Preis", "unit": "EUR"})]:
                    data = await client.call_tool(tool, args)
                    self.assertEqual(data.structured_content["results"][0]["amount"], "21.30")
        asyncio.run(run())
