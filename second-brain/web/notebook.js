'use strict';
const $ = id => document.getElementById(id);
const token = location.hash.slice(1) || sessionStorage.getItem('notebook');
if (token) sessionStorage.setItem('notebook', token);
history.replaceState(null, '', '/');

let current = null, dirty = false, busy = false, page = 0, searchId = 0, pickId = 0;
const fields = ['title', 'body', 'tags', 'source'];
const day = s => new Date(s).toLocaleDateString('de-AT', {day:'2-digit', month:'short', year:'numeric'});

function alertUser(message='') {
  $('alert').textContent = message;
  $('alert').hidden = !message;
}
async function request(path, data) {
  const res = await fetch('/'+path, {method:'POST', headers:{'Content-Type':'application/json','X-Notebook-Key':token || ''},
    body:JSON.stringify(data)});
  const obj = await res.json();
  if (!res.ok) throw Error(obj.error || 'Aktion fehlgeschlagen.');
  $('openMarket').hidden = obj.demo;
  $('mode').textContent = obj.demo ? 'Demo · temporär' : 'Lokal';
  return obj;
}
async function handle(fn) {
  alertUser();
  try { await fn(); }
  catch(e) { alertUser(e instanceof TypeError ? 'Keine Verbindung zum Notizbuch.' : e.message); }
}
function make(tag, text, cls) {
  const el=document.createElement(tag);
  if(text !== undefined) el.textContent=text;
  if(cls) el.className=cls;
  return el;
}
function card(item, action) {
  const b = make('button',undefined,'card');
  b.dataset.id=item.id;
  b.classList.toggle('active',item.id === current?.id);
  b.append(make('strong',item.title),make('span',item.preview),
    make('small',day(item.updated)+(item.link_count ? '  ·  '+item.link_count+' verknüpft' : '')));
  b.onclick=()=>handle(action);
  return b;
}
function mark() {
  document.querySelectorAll('#results button').forEach(b=>b.classList.toggle('active',b.dataset.id===current?.id));
}
async function list(more=false) {
  const id=++searchId, q=$('query').value;
  const offset=more?page:0;
  const data=await request('search',{query:q,offset});
  if (id!==searchId) return;
  if(!more) $('results').replaceChildren();
  $('total').textContent=q?'':data.notes;
  $('listTitle').textContent=q?'Suchergebnisse':'Zuletzt bearbeitet';
  for(const item of data.items) $('results').append(card(item,()=>openNote(item.id)));
  page=offset+data.items.length;
  $('more').hidden=data.items.length!==30;
  if(!page) $('results').append(make('p',q?'Keine passenden Notizen.':'Hier erscheinen deine gespeicherten Ideen.'));
  return data;
}
function setDirty(value) {
  dirty=value;
  $('status').textContent=value ? 'Nicht gespeichert' : current ? 'Gespeichert' : '';
  $('save').disabled=!dirty || busy;
}
function mayLeave() {
  return !busy && (!dirty || confirm('Ungespeicherte Änderungen verwerfen?'));
}
function show(note, navigate=true) {
  current=note;
  for(const key of fields) $(key).value=key==='tags' ? (note?.tags || []).join(', ') : note?.[key] || '';
  $('edited').textContent=note?'Bearbeitet am '+day(note.updated):'Neue Notiz';
  if(navigate) document.body.classList.add('editing');
  setDirty(false); mark(); connections();
}
async function openNote(id) {
  if(!mayLeave())return;
  busy=true;
  const previous = fields.map(k=>$(k).value);
  try {
    const data=id?await request('note',{id}):null;
    if(previous.some((v,i)=>v!==$(fields[i]).value)) return;
    show(data);
    if(!data) $('title').focus();
    window.scrollTo(0,0);
  } finally {busy=false;$('save').disabled=!dirty;}
}
async function save() {
  if(busy||!dirty)return;
  busy=true;
  const data={title:$('title').value,body:$('body').value,source:$('source').value,
    tags:$('tags').value.split(',').map(t=>t.trim()).filter(Boolean)};
  if(current) Object.assign(data,{id:current.id,version:current.version});
  fields.forEach(k=>$(k).readOnly=true);
  $('save').disabled=true;
  try {
    const result=await request('save',data);
    show(result);
    $('query').value='';
    await list();
  } finally {
    busy=false; fields.forEach(k=>$(k).readOnly=false);
    $('save').disabled=!dirty;
  }
}
function draw(count) {
  const svg=$('map'); svg.replaceChildren();
  function shape(tag,attrs,cls) {
    const el=document.createElementNS(svg.namespaceURI,tag);
    for(const [k,v] of Object.entries(attrs)) el.setAttribute(k,v);
    if(cls) el.setAttribute('class',cls);
    svg.append(el);return el;
  }
  for(const r of [43,79,99])shape('circle',{cx:140,cy:115,r},'ring');
  const visible=Math.min(count,12);
  for(let i=0;i<visible;i++){
    const a=2*Math.PI*i/visible-1.57, x=140+79*Math.cos(a), y=115+79*Math.sin(a);
    shape('line',{x1:140,y1:115,x2:x,y2:y},'wire');
    const node=shape('circle',{cx:x,cy:y,r:15},'node target');
    const tip=document.createElementNS(svg.namespaceURI,'title'); tip.textContent=current.links[i].title; node.append(tip);
    node.onclick=()=>handle(()=>openNote(current.links[i].id));
    shape('text',{x,y:y+1}).textContent=String(i+1).padStart(2,'0');
  }
  if(!visible) for(let i=0;i<24;i++){
    const a=Math.PI*i/12;
    shape('circle',{cx:140+79*Math.cos(a),cy:115+79*Math.sin(a),r:i%3===0?2:1},'wire');
  }
  shape('circle',{cx:140,cy:115,r:21},'node');
  shape('circle',{cx:140,cy:115,r:10},'hub');
}
function connections(){
  const links=current?.links || [];
  $('count').textContent=links.length;
  $('linked').replaceChildren(); draw(links.length);
  $('guide').textContent=!current?'Speichere zuerst eine Notiz. Danach kannst du sie mit anderen verbinden.':
    links.length>12?'Die Karte zeigt die ersten zwölf Verknüpfungen.':links.length?'':'Diese Notiz ist noch nicht verknüpft.';
  $('guide').hidden=!$('guide').textContent;
  $('join').disabled=!current;
  links.forEach((item,i)=>{
    const row=make('div',undefined,'link'), link=make('button',item.title), remove=make('button','×');
    link.prepend(make('b',String(i+1).padStart(2,'0')));
    link.title=item.title;link.onclick=()=>handle(()=>openNote(item.id));
    remove.setAttribute('aria-label','Verknüpfung lösen mit '+item.title);
    remove.onclick=()=>{if(confirm('Verknüpfung mit „'+item.title+'“ lösen? Beide Notizen bleiben erhalten.'))
      handle(()=>connect(item.id,'unlink'));};
    row.append(link,remove);$('linked').append(row);
  });
}
async function connect(other,route='link') {
  if(!current||busy)return;
  busy=true;
  try{
    await request(route,{id:current.id,other});
    $('picker').close();
    current.links=(await request('note',{id:current.id})).links;
    connections();await list();
  }finally{busy=false;$('save').disabled=!dirty;}
}
async function candidates(){
  const id=++pickId;
  const data=await request('search',{query:$('filter').value});
  if(id!==pickId)return;
  const items=data.items.filter(item=>item.id!==current.id&&!current.links.some(l=>l.id===item.id));
  $('matches').replaceChildren(...items.map(item=>card(item,()=>connect(item.id))));
  if(!items.length)$('matches').append(make('p','Keine weiteren Treffer. Suche nach einer anderen Notiz.'));
}
$('edit').oninput=()=>setDirty(true);
$('edit').onsubmit=e=>{e.preventDefault();handle(save);};
$('back').onclick=()=>{if(!mayLeave())return;show(current,false);document.body.classList.remove('editing');};
$('create').onclick=()=>handle(()=>openNote(null));
$('query').oninput=()=>handle(()=>list());
$('more').onclick=()=>handle(()=>list(true));
$('join').onclick=()=>handle(async()=>{if(busy)return;$('filter').value='';await candidates();$('picker').showModal();$('filter').focus();});
$('filter').oninput=()=>handle(candidates);
$('close').onclick=()=>$('picker').close();
document.addEventListener('keydown',e=>{if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='s'){
  e.preventDefault();if(!$('picker').open&&!$('market').open)$('edit').requestSubmit();
}});
window.addEventListener('beforeunload',e=>{if(dirty){e.preventDefault();e.returnValue=true;}});
handle(async()=>{
  const data=await list();
  if(!data || dirty || busy || current)return;
  const first=data.items[0];
  const note=first?await request('note',{id:first.id}):null;
  if(!dirty&&!busy&&!current)show(note,false);
});

// The market view only works with explicitly recorded observations.
const marketStatus=$('marketStatus');
let marketRequest=0;
function fillOptions(el, label, pairs) {
  el.replaceChildren(new Option(label,''));
  for(const [key,value] of pairs) el.add(new Option(value,key));
}
function formatNumber(s){
  const [whole,fraction]=String(s).split('.');
  return BigInt(whole).toLocaleString('de-AT')+(fraction?','+fraction:'');
}
function displayDate(s){
  return s.split('-').reverse().join('.');
}
async function loadMarket(reset=false){
  const id=++marketRequest;
  marketStatus.textContent='Werte werden geladen …';
  const [metric='',unit='']=reset?[]:JSON.parse($('measure').value||'[]');
  const company=reset?'':$('business').value;
  const history=reset?false:$('timeline').checked;
  const data=await request('market',{metric,unit,company,history});
  if(id!==marketRequest)return;
  if(reset){
    $('timeline').checked=false;
    const series=new Map(), companies=new Map();
    for(const entry of data.results){
      series.set(JSON.stringify([entry.metric,entry.unit]),entry.metric+' · '+entry.unit);
      companies.set(entry.company.toLowerCase(),entry.company);
    }
    fillOptions($('measure'),'Alle Kennzahlen',series);
    fillOptions($('business'),'Alle Unternehmen',companies);
  }
  $('values').replaceChildren();
  marketStatus.textContent=data.truncated?'Die ersten 100 Werte werden angezeigt.':
    !data.results.length?'Keine Werte für diese Auswahl.':history?'Verlauf nach Stichtag':'Letzter Stand je Unternehmen und Kennzahl';
  for(const row of data.results){
    const block=make('article');
    const title=make('div',undefined,'row');
    title.append(make('strong',row.company),make('strong',formatNumber(row.amount)+' '+row.unit,'number'));
    block.append(title,make('div',row.metric+' · '+displayDate(row.observed_on),'metric'),
      make('p','Quelle · '+row.source));
    if(row.previous!==null){
      const difference=(Number(row.difference)>0?'+':'')+formatNumber(row.difference)+' '+row.unit;
      const change=row.change_pct===null?'': ' ('+(Number(row.change_pct)>0?'+':'')+formatNumber(row.change_pct)+' %)';
      block.append(make('div',difference+change+' seit '+displayDate(row.previous_date),'change'),
        make('p','Vorher '+formatNumber(row.previous)+' '+row.unit+' · '+row.previous_source));
    }
    if(row.note_id){
      const linked=make('button','Verknüpfte Notiz öffnen','subtle');
      linked.onclick=()=>{$('market').close();handle(()=>openNote(row.note_id));};
      block.append(linked);
    }
    $('values').append(block);
  }
}
function marketError(err){marketStatus.textContent=err.message || 'Fehler beim Laden.';}
$('openMarket').onclick=()=>{
  const attach=$('observation').elements.attach;
  attach.disabled=!current;attach.checked=false;
  $('market').showModal();loadMarket(true).catch(marketError);
};
$('closeMarket').onclick=()=>$('market').close();
for(const name of ['measure','business','timeline'])$(name).onchange=()=>loadMarket().catch(marketError);
$('observation').onsubmit=async e=>{
  e.preventDefault();
  const values=Object.fromEntries(new FormData(e.target));
  values.amount=values.amount.trim().replace(',','.');
  if(values.attach && current)values.note_id=current.id;
  const saveButton=e.target.querySelector('button');
  saveButton.disabled=true;
  try {
    await request('record',values);
    e.target.reset();$('entryPanel').open=false;
    await loadMarket(true);
  }catch(err){marketError(err);}
  finally{saveButton.disabled=false;}
};
