// Uni-RAG Web-App (Handy + PC). Kein Framework, damit nichts gebaut werden muss.
const $ = (s) => document.querySelector(s);
const chat = $('#chat'), form = $('#ask'), q = $('#question'), send = $('#send');
let token = localStorage.getItem('unirag-token') || '';

async function api(path, opts = {}) {
  const res = await fetch(path, {
    ...opts,
    headers: { 'Content-Type': 'application/json', 'X-Access-Token': token, ...(opts.headers || {}) },
  });
  if (res.status === 401) { showLogin(); throw new Error('Zugangscode fehlt oder ist falsch.'); }
  if (!res.ok) throw new Error((await res.json().catch(() => ({}))).error || `Fehler ${res.status}`);
  return res.json();
}

function showLogin(msg) {
  $('#login').hidden = false; form.hidden = true;
  const err = $('#login-error');
  err.textContent = msg || ''; err.hidden = !msg;
  $('#token').focus();
}
function showAsk() { $('#login').hidden = true; $('#login-error').hidden = true; form.hidden = false; }

// "Speichern" prüft den Code sofort, statt erst bei der nächsten Frage zu scheitern.
$('#login').addEventListener('submit', async (e) => {
  e.preventDefault();
  const candidate = $('#token').value.trim();
  if (!candidate) { showLogin('Bitte Zugangscode eingeben.'); return; }
  token = candidate;
  if (await loadCourses()) {
    localStorage.setItem('unirag-token', token);
    $('#token').value = '';
    showAsk();
  } else {
    localStorage.removeItem('unirag-token');
    showLogin('Zugangscode ist falsch.');
  }
});

/** Lädt die Kurse; true = Zugangscode passt. */
async function loadCourses() {
  try {
    const courses = await api('/api/courses');
    const sel = $('#course');
    sel.length = 1;
    courses.forEach((c) => sel.add(new Option(c, c)));
    return true;
  } catch (err) {
    if (!$('#login').hidden && err.message !== 'Zugangscode fehlt oder ist falsch.') showLogin(err.message);
    return false;
  }
}

function bubble(cls, text) {
  const el = document.createElement('div');
  el.className = `msg ${cls}`;
  el.textContent = text;
  chat.append(el);
  chat.scrollTop = chat.scrollHeight;
  return el;
}

// Nur PDFs lassen sich im Browser an der richtigen Stelle öffnen.
const isPdf = (s) => /\.pdf$/i.test(s.path);

function fileLink(s) {
  const t = token ? `&t=${encodeURIComponent(token)}` : '';
  return `/api/file?path=${encodeURIComponent(s.path)}${t}#page=${s.page}`;
}

// "Seite 3", "Folie 12", "Abschnitt 2", "Zellen 4–9"
function where(s) {
  const unit = s.unit || 'Seite';
  if (s.pageEnd && s.pageEnd !== s.page) return `${unit === 'Zelle' ? 'Zellen' : unit} ${s.page}–${s.pageEnd}`;
  return `${unit} ${s.page}`;
}

// Link für PDFs, sonst ein nicht klickbares Element mit Dateiname + Stelle
function sourceEl(s, tag) {
  const el = document.createElement(isPdf(s) ? 'a' : tag);
  if (isPdf(s)) { el.href = fileLink(s); el.target = '_blank'; }
  return el;
}

function renderAnswer(el, data) {
  el.classList.remove('typing');
  if (!data.grounded) el.classList.add('nosource');
  // [n] im Text zu Links auf die Quelle machen
  el.textContent = '';
  const byN = Object.fromEntries(data.sources.map((s) => [s.n, s]));
  data.answer.split(/(\[\d+])/).forEach((part) => {
    const m = part.match(/^\[(\d+)]$/);
    if (m && byN[m[1]]) {
      const a = sourceEl(byN[m[1]], 'span');
      a.classList.add('cite'); a.textContent = part;
      a.title = `${byN[m[1]].file}, ${where(byN[m[1]])}`;
      el.append(a);
    } else el.append(part);
  });
  if (data.grounded && data.sources.length) {
    const box = document.createElement('div');
    box.className = 'sources';
    data.sources.filter((s) => s.cited).concat(data.sources.filter((s) => !s.cited)).forEach((s) => {
      const a = sourceEl(s, 'div');
      a.className = `${s.cited ? 'cited' : 'uncited'}${isPdf(s) ? '' : ' nolink'}`;
      a.innerHTML = `<b>[${s.n}]</b> `;
      a.append(`${s.file} · ${where(s)} · ${s.course}`);
      const sm = document.createElement('small');
      const how = s.score > 0 ? `Ähnlichkeit ${s.score.toFixed(2)}` : 'gefunden über Suchbegriffe';
      sm.textContent = `${how}${s.cited ? '' : ' · nicht zitiert'}`;
      a.append(sm);
      box.append(a);
    });
    el.append(box);
  }
}

form.addEventListener('submit', async (e) => {
  e.preventDefault();
  const question = q.value.trim();
  if (!question) return;
  chat.querySelector('.hint')?.remove();
  bubble('user', question);
  q.value = ''; send.disabled = true;
  const el = bubble('bot typing', 'Suche in deinen Unterlagen …');
  try {
    renderAnswer(el, await api('/api/ask', {
      method: 'POST',
      body: JSON.stringify({ question, course: $('#course').value || null }),
    }));
  } catch (err) {
    el.classList.remove('typing'); el.textContent = `⚠ ${err.message}`;
  } finally { send.disabled = false; q.focus(); }
});

q.addEventListener('keydown', (e) => {   // Enter = senden, Shift+Enter = neue Zeile (PC)
  if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); form.requestSubmit(); }
});
chat.addEventListener('click', (e) => {
  if (e.target.classList.contains('example')) { q.value = e.target.textContent; form.requestSubmit(); }
});

if ('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js');
// Beim Start: gespeicherten Code prüfen, sonst gleich das Login zeigen.
if (token) loadCourses().then((ok) => (ok ? showAsk() : showLogin('Gespeicherter Zugangscode passt nicht mehr.')));
else showLogin();
