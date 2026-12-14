// Personal Assistant web app (phone + PC). No framework, so nothing needs to be built.
// Chats are stored on the server; answers arrive as Server-Sent Events read via fetch.
const $ = (s) => document.querySelector(s);
const chatEl = $('#chat'), form = $('#ask'), q = $('#question'), send = $('#send'), courseSel = $('#course');
let token = localStorage.getItem('unirag-token') || '';
let chatId = Number(localStorage.getItem('va-chat')) || null;
let chat = null;          // {id, title, course}
let streaming = null;     // AbortController of the running answer
let editFrom = null;      // id of the question being edited

const LOGIN_ERROR = 'Zugangscode fehlt oder ist falsch.';

async function api(path, opts = {}) {
  const res = await fetch(path, {
    ...opts,
    headers: { 'Content-Type': 'application/json', 'X-Access-Token': token, ...(opts.headers || {}) },
  });
  if (res.status === 401) { showLogin(); throw new Error(LOGIN_ERROR); }
  if (!res.ok) throw new Error((await res.json().catch(() => ({}))).error || `Fehler ${res.status}`);
  return res.status === 204 ? null : res;
}
const json = async (path, opts) => (await api(path, opts)).json();

// ---------- login ----------
function showLogin(msg) {
  $('#login').hidden = false; form.hidden = true;
  const err = $('#login-error');
  err.textContent = msg || ''; err.hidden = !msg;
  $('#token').focus();
}
function showAsk() { $('#login').hidden = true; $('#login-error').hidden = true; form.hidden = false; }

// "Speichern" checks the code right away instead of failing on the next question.
$('#login').addEventListener('submit', async (e) => {
  e.preventDefault();
  const candidate = $('#token').value.trim();
  if (!candidate) { showLogin('Bitte Zugangscode eingeben.'); return; }
  token = candidate;
  if (await loadCourses()) {
    localStorage.setItem('unirag-token', token);
    $('#token').value = '';
    showAsk();
    start();
  } else {
    localStorage.removeItem('unirag-token');
    showLogin('Zugangscode ist falsch.');
  }
});

// Filter value: "" = everything, "c|<collection>" = one collection, "f|<collection>|<course>" = one course.
const scopeValue = (collection, course) => (course ? `f|${collection || ''}|${course}` : collection ? `c|${collection}` : '');
function scopeOf(value) {
  const [kind, collection, course] = (value || '').split('|');
  if (kind === 'f') return { collection: collection || null, course };
  if (kind === 'c') return { collection, course: null };
  return { collection: null, course: null };
}

/** Loads collections and courses into the filter; true = the access code works. */
async function loadCourses() {
  try {
    const collections = await json('/api/collections');
    courseSel.length = 1;
    courseSel.querySelectorAll('optgroup').forEach((g) => g.remove());
    Object.entries(collections).forEach(([name, courses]) => {
      const group = document.createElement('optgroup');
      group.label = name;
      group.append(new Option(`Ganze Sammlung „${name}“`, scopeValue(name, null)));
      courses.forEach((c) => group.append(new Option(c, scopeValue(name, c))));
      courseSel.append(group);
    });
    return true;
  } catch (err) {
    if (!$('#login').hidden && err.message !== LOGIN_ERROR) showLogin(err.message);
    return false;
  }
}

// ---------- chat list ----------
function openDrawer(open) { $('#drawer').hidden = !open; $('#backdrop').hidden = !open; }
$('#open-drawer').addEventListener('click', () => { refreshList(); openDrawer(true); });
$('#close-drawer').addEventListener('click', () => openDrawer(false));
$('#backdrop').addEventListener('click', () => openDrawer(false));
$('#new-chat').addEventListener('click', () => { newChat(); openDrawer(false); });

async function refreshList() {
  const list = $('#chat-list');
  try {
    const chats = await json('/api/chats');
    list.textContent = '';
    if (!chats.length) list.innerHTML = '<p class="empty">Noch keine Chats.</p>';
    chats.forEach((c) => {
      const row = document.createElement('div');
      row.className = `chat-row${c.id === chatId ? ' active' : ''}`;
      const open = document.createElement('button');
      open.className = 'chat-open'; open.textContent = c.title;
      open.title = [c.title, c.collection, c.course].filter(Boolean).join(' · ');
      open.addEventListener('click', () => { openChat(c.id); openDrawer(false); });
      const ren = iconButton('✎', 'Umbenennen', async () => {
        const title = prompt('Neuer Name', c.title);
        if (!title || !title.trim()) return;
        await json(`/api/chats/${c.id}`, {
          method: 'PATCH', body: JSON.stringify({ title, collection: c.collection, course: c.course }),
        });
        if (c.id === chatId) { chat.title = title.trim(); $('#chat-title').textContent = chat.title; }
        refreshList();
      });
      const del = iconButton('🗑', 'Löschen', async () => {
        if (!confirm(`„${c.title}“ löschen?`)) return;
        await api(`/api/chats/${c.id}`, { method: 'DELETE' });
        if (c.id === chatId) newChat();
        refreshList();
      });
      row.append(open, ren, del);
      list.append(row);
    });
  } catch (err) { list.textContent = `⚠ ${err.message}`; }
}

function iconButton(text, label, onClick) {
  const b = document.createElement('button');
  b.className = 'icon'; b.textContent = text; b.title = label; b.setAttribute('aria-label', label);
  b.addEventListener('click', onClick);
  return b;
}

// ---------- open / new chat ----------
function newChat() {
  stopStreaming();
  chat = null; chatId = null; localStorage.removeItem('va-chat');
  cancelEdit();
  $('#chat-title').textContent = 'Neuer Chat';
  chatEl.innerHTML = `<div class="hint">Stell eine Frage zu deinen Unterlagen, z. B.<br>
    <button class="example">Wie habe ich in meiner Bachelorarbeit geprüft, ob die SHAP-Rangfolge stabil bleibt?</button></div>`;
  q.focus();
}

async function openChat(id) {
  stopStreaming();
  cancelEdit();
  try {
    const view = await json(`/api/chats/${id}`);
    chat = view.chat; chatId = chat.id;
    localStorage.setItem('va-chat', chatId);
    $('#chat-title').textContent = chat.title;
    courseSel.value = scopeValue(chat.collection, chat.course);
    if (courseSel.selectedIndex < 0) courseSel.value = '';
    chatEl.textContent = '';
    view.messages.forEach((m) => {
      if (m.role === 'user') userBubble(m.content, m.id);
      else renderAnswer(botBubble(), m);
    });
    markLastAnswer();
    chatEl.scrollTop = chatEl.scrollHeight;
  } catch (err) {
    if (err.message !== LOGIN_ERROR) newChat();
  }
}

// The filter belongs to the chat: changing it updates the open chat.
courseSel.addEventListener('change', async () => {
  if (!chat) return;
  chat = await json(`/api/chats/${chat.id}`, {
    method: 'PATCH', body: JSON.stringify({ title: chat.title, ...scopeOf(courseSel.value) }),
  });
});

// ---------- messages ----------
function userBubble(text, id) {
  const el = document.createElement('div');
  el.className = 'msg user';
  el.textContent = text;
  if (id) el.dataset.id = id;
  const edit = document.createElement('button');
  edit.className = 'msg-action'; edit.textContent = '✎'; edit.title = 'Frage bearbeiten';
  edit.addEventListener('click', () => startEdit(el));
  el.append(edit);
  chatEl.append(el);
  chatEl.scrollTop = chatEl.scrollHeight;
  return el;
}

function botBubble() {
  const el = document.createElement('div');
  el.className = 'msg bot';
  chatEl.append(el);
  return el;
}

/** Only the newest answer gets a "regenerate" button. */
function markLastAnswer() {
  chatEl.querySelectorAll('.regen').forEach((b) => b.remove());
  const bots = chatEl.querySelectorAll('.msg.bot');
  const last = bots[bots.length - 1];
  if (!last || streaming) return;
  const b = document.createElement('button');
  b.className = 'regen'; b.textContent = '↻ neu antworten';
  b.addEventListener('click', regenerate);
  last.append(b);
}

// Only PDFs can be opened in the browser at the right place.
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

// Link for PDFs and web sources (GitHub), otherwise a non-clickable element with file name + location
const linkOf = (s) => (s.url ? s.url : isPdf(s) ? fileLink(s) : null);
function sourceEl(s, tag) {
  const href = linkOf(s);
  const el = document.createElement(href ? 'a' : tag);
  if (href) { el.href = href; el.target = '_blank'; el.rel = 'noopener'; }
  return el;
}

/** Renders a finished answer: [n] become links, sources listed below. data = {content|answer, grounded, stopped, sources} */
function renderAnswer(el, data) {
  const text = data.answer ?? data.content ?? '';
  const sources = data.sources || [];
  el.className = 'msg bot';
  if (!data.grounded) el.classList.add('nosource');
  el.textContent = '';
  const byN = Object.fromEntries(sources.map((s) => [s.n, s]));
  text.split(/(\[\d+])/).forEach((part) => {
    const m = part.match(/^\[(\d+)]$/);
    if (m && byN[m[1]]) {
      const a = sourceEl(byN[m[1]], 'span');
      a.classList.add('cite'); a.textContent = part;
      a.title = `${byN[m[1]].file}, ${where(byN[m[1]])}`;
      el.append(a);
    } else el.append(part);
  });
  if (data.stopped) {
    const s = document.createElement('div');
    s.className = 'stopped'; s.textContent = 'abgebrochen';
    el.append(s);
  }
  if (sources.length && (data.grounded || data.stopped)) {
    const box = document.createElement('div');
    box.className = 'sources';
    sources.filter((s) => s.cited).concat(sources.filter((s) => !s.cited)).forEach((s) => {
      const a = sourceEl(s, 'div');
      a.className = `${s.cited ? 'cited' : 'uncited'}${linkOf(s) ? '' : ' nolink'}`;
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

// ---------- edit / regenerate ----------
function startEdit(userEl) {
  if (streaming) return;
  editFrom = Number(userEl.dataset.id);
  if (!editFrom) return;
  q.value = userEl.firstChild.textContent;
  $('#editing').hidden = false;
  chatEl.querySelectorAll('.msg').forEach((m) => m.classList.remove('editing'));
  userEl.classList.add('editing');
  q.focus();
}

function cancelEdit() {
  editFrom = null;
  $('#editing').hidden = true;
  chatEl.querySelectorAll('.editing').forEach((m) => m.classList.remove('editing'));
}
$('#cancel-edit').addEventListener('click', () => { cancelEdit(); q.value = ''; });

/** Removes the message with this id and everything after it from the screen. */
function cutFrom(id) {
  const el = chatEl.querySelector(`.msg[data-id="${id}"]`);
  if (!el) return;
  while (el.nextSibling) el.nextSibling.remove();
  el.remove();
}

function regenerate() {
  const users = chatEl.querySelectorAll('.msg.user[data-id]');
  const last = users[users.length - 1];
  if (!last || streaming) return;
  ask(last.firstChild.textContent, Number(last.dataset.id));
}

// ---------- asking ----------
function stopStreaming() {
  if (streaming) { streaming.abort(); streaming = null; }
}

function setBusy(busy) {
  send.textContent = busy ? '■' : '➤';
  send.setAttribute('aria-label', busy ? 'Stopp' : 'Senden');
  send.classList.toggle('stop', busy);
}

/** Reads a Server-Sent Events stream and calls onEvent(name, data) for each event. */
async function readEvents(res, onEvent) {
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buf = '';
  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    buf += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n');
    let cut;
    while ((cut = buf.indexOf('\n\n')) >= 0) {
      const block = buf.slice(0, cut); buf = buf.slice(cut + 2);
      let name = 'message'; const data = [];
      block.split('\n').forEach((line) => {
        if (line.startsWith('event:')) name = line.slice(6).trim();
        else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''));
      });
      if (data.length) onEvent(name, JSON.parse(data.join('\n')));
    }
  }
}

async function ask(question, replaceFrom = null) {
  chatEl.querySelector('.hint')?.remove();
  if (!chat) {
    chat = await json('/api/chats', { method: 'POST', body: JSON.stringify(scopeOf(courseSel.value)) });
    chatId = chat.id; localStorage.setItem('va-chat', chatId);
  }
  if (replaceFrom) cutFrom(replaceFrom);
  const userEl = userBubble(question);
  const el = botBubble();
  el.classList.add('typing'); el.textContent = 'Suche in deinen Unterlagen …';
  streaming = new AbortController();
  setBusy(true);
  markLastAnswer();
  let text = '', sources = [], finished = false;
  try {
    const res = await api(`/api/chats/${chat.id}/send`, {
      method: 'POST', signal: streaming.signal,
      body: JSON.stringify({ question, replaceFrom }),
    });
    await readEvents(res, (name, data) => {
      if (name === 'started') userEl.dataset.id = data.questionId;
      else if (name === 'sources') { sources = data; el.textContent = 'Antwort wird geschrieben …'; }
      else if (name === 'token') {
        if (!text) { el.classList.remove('typing'); el.textContent = ''; }
        text += data.text; el.textContent = text;
        chatEl.scrollTop = chatEl.scrollHeight;
      } else if (name === 'done') { finished = true; renderAnswer(el, data); }
      else if (name === 'error') { finished = true; el.className = 'msg bot error'; el.textContent = `⚠ ${data.error}`; }
    });
    if (!finished) renderAnswer(el, { answer: text, sources, stopped: true, grounded: false });
  } catch (err) {
    if (err.name === 'AbortError') {
      if (text) renderAnswer(el, { answer: text, sources, stopped: true, grounded: false });
      else el.remove();
    } else { el.className = 'msg bot error'; el.textContent = `⚠ ${err.message}`; }
  } finally {
    streaming = null; setBusy(false);
    markLastAnswer();
    if (chat.title === 'Neuer Chat' || $('#chat-title').textContent === 'Neuer Chat') {
      json(`/api/chats/${chat.id}`).then((v) => { chat = v.chat; $('#chat-title').textContent = chat.title; }).catch(() => {});
    }
    q.focus();
  }
}

form.addEventListener('submit', (e) => {
  e.preventDefault();
  if (streaming) { stopStreaming(); return; }
  const question = q.value.trim();
  if (!question) return;
  const from = editFrom;
  cancelEdit();
  q.value = '';
  ask(question, from);
});

// While an answer is streaming the send button is a stop button (bypasses form validation).
send.addEventListener('click', (e) => {
  if (streaming) { e.preventDefault(); stopStreaming(); }
});

q.addEventListener('keydown', (e) => {   // Enter = send, Shift+Enter = new line (PC)
  if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); form.requestSubmit(); }
});
chatEl.addEventListener('click', (e) => {
  if (e.target.classList.contains('example')) { q.value = e.target.textContent; form.requestSubmit(); }
});

function start() {
  if (chatId) openChat(chatId); else newChat();
}

if ('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js');
// On start: check the stored code, otherwise show the login right away.
if (token) loadCourses().then((ok) => (ok ? (showAsk(), start()) : showLogin('Gespeicherter Zugangscode passt nicht mehr.')));
else showLogin();
