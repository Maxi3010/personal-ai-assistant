"""Opt-in, read-only adapters. No account login or network access on import."""
from datetime import datetime, timedelta, timezone
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import re
from threading import Lock
from urllib.parse import quote

from memory_store import checked, NoteError

GMAIL = "https://gmail.googleapis.com/gmail/v1/users/me"
GRAPH = "https://graph.microsoft.com/v1.0/me"
GOOGLE_READ = "https://www.googleapis.com/auth/gmail.readonly"
MS_SCOPES = {"outlook": "Mail.ReadBasic", "calendar": "Calendars.ReadBasic", "onedrive": "Files.Read"}


class SourceError(ValueError):
    """Do not forward provider errors, headers, tokens or local paths to clients."""


def document_token():
    import yaml
    token = os.environ.get("UNIRAG_TOKEN", "").strip()
    if not token:
        config = Path(__file__).resolve().parents[1] / "backend/config/application-local.yml"
        data = yaml.safe_load(config.read_text(encoding="utf-8-sig"))
        token = str(data["unirag"]["access-token"]).strip()
    if not token or token.startswith("$") or "\n" in token or "\r" in token:
        raise SourceError("Lokaler Zugangscode fehlt.")
    return token


def documents(question, course=""):
    """No chat history. Only return referenced locations, never passage text or paths."""
    question = checked(question, 2000)
    course = checked(course, 200, True)
    conn = HTTPConnection("127.0.0.1", 8080, timeout=300)
    try:
        conn.request("POST", "/api/ask", json.dumps({"question": question, "course": course or None}),
                     {"X-Access-Token": document_token(), "Content-Type": "application/json"})
        with conn.getresponse() as response:
            if response.status != 200:
                raise SourceError(f"Personal Assistant meldet HTTP {response.status}.")
            result = json.loads(response.read(2_000_000))
        text = result.get("answer", "").strip()
        cited = {s["n"]: s for s in result["sources"] if s.get("cited")}
        nums = {int(n) for n in re.findall(r"\[([0-9]+)\]", text)}
        if not result.get("grounded") or not nums or not nums.issubset(cited) or result.get("stopped"):
            return {"grounded": False, "answer": "Kein ausreichender Beleg gefunden.", "sources": []}
        fields = ("n", "file", "unit", "page", "pageEnd", "course", "collection")
        return {"grounded": True, "answer": text,
                "sources": [{k: cited[i].get(k) for k in fields} for i in sorted(nums)]}
    except SourceError:
        raise
    except Exception:
        raise SourceError("Lokale Dokumentensuche nicht erreichbar. Prüfe App und Zugangscode.") from None
    finally:
        conn.close()


class Accounts:
    """Interactive desktop OAuth on first explicit use. The token cache lives only in memory."""
    def __init__(self, enabled):
        self.enabled = frozenset(enabled)
        self.lock = Lock()
        self.google = self.microsoft = self.account = None

    def token(self, service):
        if service not in self.enabled:
            raise SourceError("Quelle nicht aktiviert.")
        with self.lock:
            try:
                if service == "gmail":
                    return self._google()
                return self._microsoft(MS_SCOPES[service])
            except Exception:
                raise SourceError("Anmeldung fehlgeschlagen. Prüfe die lokale OAuth-Konfiguration.") from None

    def _google(self):
        from google_auth_oauthlib.flow import InstalledAppFlow
        if not self.google or not self.google.valid:
            conf = json.loads(Path(os.environ["BRAIN_GOOGLE_CLIENT_FILE"]).read_text(encoding="utf-8-sig"))
            info = conf["installed"]
            if (info["auth_uri"] != "https://accounts.google.com/o/oauth2/auth"
                    or info["token_uri"] != "https://oauth2.googleapis.com/token"):
                raise ValueError()
            flow = InstalledAppFlow.from_client_config(conf, [GOOGLE_READ], autogenerate_code_verifier=True)
            self.google = flow.run_local_server(host="127.0.0.1", port=0, authorization_prompt_message=None,
                                                timeout_seconds=120, access_type="online")
        return self.google.token

    def _microsoft(self, permission):
        import msal
        if self.microsoft is None:
            self.microsoft = msal.PublicClientApplication(
                os.environ["BRAIN_MICROSOFT_CLIENT_ID"], authority="https://login.microsoftonline.com/common",
                exclude_scopes=["offline_access"])
        scopes = [permission]
        result = self.microsoft.acquire_token_silent(scopes, account=self.account) if self.account else None
        if not result or "access_token" not in result:
            result = self.microsoft.acquire_token_interactive(scopes=scopes, timeout=120)
            accounts = self.microsoft.get_accounts()
            self.account = accounts[0] if len(accounts) == 1 else None
        return result["access_token"]

    def fetch(self, service, path, params):
        import requests
        token = self.token(service)
        base = GMAIL if service == "gmail" else GRAPH
        try:
            with requests.get(base + path, params=params, headers={"Authorization": "Bearer " + token},
                              allow_redirects=False, timeout=(6, 18)) as response:
                if response.status_code != 200:
                    raise SourceError(f"Quelle meldet HTTP {response.status_code}.")
                result = response.json()
                if not isinstance(result, dict):
                    raise ValueError()
                return result
        except SourceError:
            raise
        except Exception:
            raise SourceError("Die externe Quelle antwortet nicht wie erwartet.") from None


def check_limit(limit):
    if type(limit) is not int or not 1 <= limit <= 10:
        raise NoteError("Bitte wähle eine Trefferzahl zwischen 1 und 10.")
    return limit


def gmail_search(fetch, query, limit=5):
    data = fetch("gmail", "/messages", {"q": checked(query, 200), "maxResults": check_limit(limit)})
    results = []
    for item in data.get("messages", [])[:limit]:
        mid = item["id"]
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", mid):
            raise SourceError("Ungültige Nachrichten-ID.")
        message = fetch("gmail", "/messages/" + mid,
                        {"format": "metadata", "metadataHeaders": ["From", "Subject", "Date"],
                         "fields": "id,payload/headers,snippet"})
        headers = {h["name"].lower(): h["value"][:300] for h in message.get("payload", {}).get("headers", [])}
        results.append({"source": "gmail:" + mid, "subject": headers.get("subject", ""),
                        "from": headers.get("from", ""), "date": headers.get("date", ""),
                        "preview": message.get("snippet", "")[:300]})
    return {"results": results}


def outlook_search(fetch, query, limit=5):
    term = checked(query, 200).replace("\\", "\\\\").replace('"', '\\"')
    data = fetch("outlook", "/messages", {"$search": '"' + term + '"', "$top": check_limit(limit),
                                          "$select": "id,subject,from,receivedDateTime"})
    return {"results": [{"source": "outlook:" + x["id"], "subject": (x.get("subject") or "")[:300],
                         "from": ((x.get("from") or {}).get("emailAddress") or {}).get("address", ""),
                         "date": x.get("receivedDateTime")} for x in data.get("value", [])[:limit]]}


def upcoming(fetch, days=7, limit=5):
    if type(days) is not int or not 1 <= days <= 31:
        raise NoteError("Wähle einen Zeitraum von 1 bis 31 Tagen.")
    start = datetime.now(timezone.utc)
    data = fetch("calendar", "/calendarView", {
        "startDateTime": start.isoformat(), "endDateTime": (start + timedelta(days=days)).isoformat(),
        "$top": check_limit(limit), "$orderby": "start/dateTime", "$select": "id,subject,start,end,isCancelled"})
    return {"results": [{"source": "calendar:" + x["id"], "subject": (x.get("subject") or "")[:300],
                         "start": x.get("start"), "end": x.get("end")}
                        for x in data.get("value", [])[:limit] if not x.get("isCancelled")]}


def onedrive_search(fetch, query, limit=5):
    text = checked(query, 200)
    if any(c in text for c in "/\\?#"):
        raise NoteError("Bitte gib einen Suchbegriff ohne Pfad an.")
    term = quote(text.replace("'", "''"), safe="")
    data = fetch("onedrive", "/drive/root/search(q='" + term + "')",
                 {"$top": check_limit(limit), "$select": "id,name,lastModifiedDateTime"})
    return {"results": [{"source": "onedrive:" + x["id"], "name": x.get("name"),
                         "modified": x.get("lastModifiedDateTime")} for x in data.get("value", [])[:limit]]}
