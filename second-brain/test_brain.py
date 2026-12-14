"""Offline test suite. No personal data, model calls, cloud accounts or client registrations."""
import asyncio
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
import json
from pathlib import Path
import sys
import tempfile
from threading import Thread
import unittest
from unittest.mock import patch, MagicMock
from urllib.parse import urlsplit

from mcp import Client, StdioServerParameters
from memory_store import Notebook, NoteError
from notebook import create_server
from server import build_server
import sources


class TemporaryBook(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "notes.sqlite3"
        self.book = Notebook(self.path)


class StorageTests(TemporaryBook):
    def test_prefix_and_tag(self):
        a = self.book.save("Beispiel", "Übung zur Datenbank", ["Wissen", "wissen"])
        self.assertEqual(self.book.search("ubu wiss daten")[0]["id"], a["id"])
        self.assertEqual(a["tags"], ["wissen"])
        self.assertEqual(self.book.search('***"" -;'), [])
        self.assertEqual(self.book.search('"OR" UNION SELECT'), [])
        self.assertEqual(Notebook(self.path).get(a["id"]), a)

    def test_edit_preserves_links_and_replaces_index(self):
        a = self.book.save("Mond", "Erste Idee")
        b = self.book.save("Venus", "Nächste Idee", related=[a["id"]])
        self.book.save("Mars", "Neu", note_id=a["id"], version=a["version"])
        self.assertEqual(self.book.get(b["id"])["links"][0]["title"], "Mars")
        self.assertEqual(self.book.search("Mond"), [])
        self.assertEqual(self.book.search("Mars")[0]["link_count"], 1)
        with self.assertRaises(NoteError):
            self.book.save("Stale", "Version", note_id=a["id"], version=a["version"])
        self.assertEqual(self.book.get(a["id"])["title"], "Mars")

    def test_atomic_save(self):
        a = self.book.save("A", "A")
        with self.assertRaises(NoteError):
            self.book.save("B", "B", related=[a["id"], "0"*32])
        self.assertEqual(self.book.counts(), {"notes": 1, "links": 0})
        self.assertEqual(self.book.search("B"), [])
        with self.assertRaises(NoteError):
            self.book.link(a["id"], a["id"])

    def test_competing_links(self):
        a, b = [self.book.save(name, name)["id"] for name in "AB"]
        with ThreadPoolExecutor(4) as threads:
            results = list(threads.map(lambda n: self.book.link(*((a, b) if n % 2 else (b, a))), range(8)))
        self.assertEqual(sum(r["created"] for r in results), 1)
        self.assertTrue(self.book.unlink(b, a)["removed"])
        self.assertEqual(self.book.get(a)["links"], [])

    def test_bounds(self):
        for args in [("", "test"), ("A", " " * 4), ("A", "Z"*20001), ("A", "B", ["x"]*21)]:
            with self.assertRaises(NoteError):
                self.book.save(*args)
        with self.assertRaises(NoteError):
            self.book.search("test", 0)

    def test_notebook_requires_secret_and_origin(self):
        server, url = create_server(self.book)
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        parsed = urlsplit(url)
        origin = "http://" + parsed.netloc
        for key, site, expected in [("", origin, 403), (parsed.fragment, "https://example.org", 403),
                                    (parsed.fragment, origin, 200)]:
            c = HTTPConnection(parsed.hostname, parsed.port, timeout=4)
            c.request("POST", "/search", "{}", {"Origin": site, "Content-Type": "application/json",
                                               "X-Notebook-Key": key})
            response = c.getresponse()
            self.assertEqual(response.status, expected)
            self.assertEqual(response.getheader("Cache-Control"), "no-store")
            response.read()
            c.close()


class AdapterTests(unittest.TestCase):
    @patch("sources.document_token", return_value="dummy")
    @patch("sources.HTTPConnection")
    def test_document_minimization(self, connection, _):
        response = connection.return_value.getresponse.return_value.__enter__.return_value
        response.status = 200
        fixture = {"grounded": True, "answer": "Test [1]", "sources": [
            {"n": 1, "cited": True, "file": "A", "path": "hidden", "snippet": "hidden", "page": 2},
            {"n": 2, "cited": False, "file": "hidden"}]}
        response.read.return_value = json.dumps(fixture)
        result = sources.documents("Test")
        self.assertEqual(result["sources"][0]["page"], 2)
        self.assertNotIn("hidden", str(result))
        connection.assert_called_once_with("127.0.0.1", 8080, timeout=300)
        fixture["answer"] = "Broken [4]"
        response.read.return_value = json.dumps(fixture)
        self.assertFalse(sources.documents("Test")["grounded"])
        response.status = 302
        with self.assertRaises(sources.SourceError):
            sources.documents("Test")

    def test_gmail_metadata(self):
        fetch = MagicMock(side_effect=[{"messages": [{"id": "abc"}]}, {
            "payload": {"headers": [{"name": "Subject", "value": "News"}], "body": "hidden"},
            "snippet": "short"}])
        result = sources.gmail_search(fetch, "subject:news")
        self.assertNotIn("hidden", str(result))
        self.assertEqual(result["results"][0]["subject"], "News")
        self.assertEqual(fetch.call_args.args[2]["format"], "metadata")

    def test_graph(self):
        fetch = MagicMock(return_value={"value": [{"id": "abc", "body": "hidden", "name": "Plan",
                                                    "subject": "Test", "isCancelled": True}]})
        self.assertNotIn("hidden", str(sources.outlook_search(fetch, "news")))
        self.assertEqual(sources.upcoming(fetch)["results"], [])
        self.assertEqual(sources.onedrive_search(fetch, "O'Brien")["results"][0]["name"], "Plan")
        self.assertIn("O%27%27Brien", fetch.call_args.args[1])
        with self.assertRaises(NoteError):
            sources.onedrive_search(fetch, "../")
        with self.assertRaises(NoteError):
            sources.upcoming(fetch, 35)

    @patch("requests.get")
    def test_read_only_no_redirects(self, get):
        accounts = sources.Accounts({"gmail"})
        with self.assertRaises(sources.SourceError):
            accounts.fetch("outlook", "/messages", {})
        get.assert_not_called()
        get.return_value.__enter__.return_value.status_code = 301
        with patch.object(accounts, "_google", return_value="dummy"):
            with self.assertRaises(sources.SourceError):
                accounts.fetch("gmail", "/messages", {})
        self.assertIs(get.call_args.kwargs["allow_redirects"], False)
        self.assertEqual(get.call_args.args[0], sources.GMAIL + "/messages")


class ProtocolTests(TemporaryBook):
    def test_real_stdio_shared_database(self):
        asyncio.run(self.shared_sessions())

    async def shared_sessions(self):
        params = StdioServerParameters(command=sys.executable, args=[
            "-B", str(Path(__file__).with_name("server.py").resolve()), "--db", str(self.path)])
        async with Client(params, read_timeout_seconds=45) as first:
            names = {t.name for t in (await first.list_tools()).tools}
            self.assertEqual(names, {"save_note", "search_notes", "read_note", "link_notes", "find_context"})
            note = await first.call_tool("save_note", {"title": "Merkur", "body": "Sonne"})
            a = note.structured_content["id"]
            async with Client(params, read_timeout_seconds=45) as second:
                b = (await second.call_tool("save_note", {"title": "Mond", "body": "Probe"})).structured_content["id"]
                link = await second.call_tool("link_notes", {"left": a, "right": b})
                self.assertTrue(link.structured_content["created"])
                results = await first.call_tool("find_context", {"query": "Sonne"})
                self.assertEqual(results.structured_content["related"][0]["id"], b)
                read = await second.call_tool("read_note", {"note_id": b})
                self.assertEqual(read.structured_content["links"][0]["id"], a)
                bad = await first.call_tool("read_note", {"note_id": "not-an-id"})
                self.assertTrue(bad.is_error)
                search = await first.call_tool("search_notes", {"query":"Mond"})
                self.assertEqual(search.structured_content["results"][0]["id"], b)
        self.assertEqual(self.book.counts(), {"notes": 2, "links": 1})

    def test_optional_tools_are_explicit(self):
        async def run():
            enabled = ["documents", "outlook", "onedrive", "calendar", "gmail"]
            async with Client(build_server(self.book, enabled)) as client:
                tools = {t.name: t for t in (await client.list_tools()).tools}
                self.assertEqual(len(tools), 10)
                for name in ("ask_documents", "search_gmail", "search_outlook", "outlook_agenda", "search_onedrive"):
                    self.assertTrue(tools[name].annotations.read_only_hint)
                with patch.object(sources.Accounts, "fetch", return_value={"messages": []}):
                    result = await client.call_tool("search_gmail", {"query": "Example"})
                    self.assertEqual(result.structured_content, {"results":[]})
            self.assertEqual(self.book.counts()["notes"], 0)
        asyncio.run(run())


if __name__ == "__main__":
    unittest.main()
