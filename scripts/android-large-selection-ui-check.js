// Exercises large-list paging and reassignment using synthetic bridge responses on an emulator.
const targets = await (await fetch('http://127.0.0.1:9225/json')).json();
const page = targets.find(target => target.url === 'https://localhost/'); if (!page) throw new Error('App WebView unavailable');
const socket = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let counter = 0; const pending = new Map();
socket.onmessage = event => {
  const message = JSON.parse(event.data);
  if (message.id && pending.has(message.id)) {
    const { resolve, reject } = pending.get(message.id); pending.delete(message.id);
    if (message.error || message.result?.exceptionDetails) reject(new Error(JSON.stringify(message.error || message.result.exceptionDetails)));
    else resolve(message.result);
  }
};
function send(method, params = {}) { const id = ++counter; return new Promise((resolve, reject) => { pending.set(id, { resolve, reject }); socket.send(JSON.stringify({ id, method, params })); }); }
async function evaluate(expression) { return (await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true })).result.value; }
async function waitFor(expression) { for (let i = 0; i < 150; i++) { if (await evaluate(expression)) return; await new Promise(resolve => setTimeout(resolve, 200)); } throw new Error('Large selection screen did not reach the expected state'); }
try {
  await send('Page.enable');
  await evaluate(`localStorage.setItem('pme.sessions.v1', JSON.stringify([{origin:{sourceType:'manual',recordId:'synthetic-session'},site:'Synthetic dive',start:{localWallTime:'2026-02-23T09:00:00',basis:'local_unverified',confirmationState:'unconfirmed'},durationSeconds:3600,gps:null,description:''}])); localStorage.removeItem('pme.batch.v1')`);
  await send('Page.reload');
  await waitFor("document.body.innerText.includes('Synthetic dive') && !![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Select photos')");
  await evaluate(`(() => {
    const cap = window.Capacitor, original = cap.nativePromise.bind(cap);
    const photos = Array.from({length:205}, (_,i) => ({uri:'content://pme-synthetic/'+i,name:'p'+String(i).padStart(3,'0')+'.jpg',size:100,modified:1,captureTime:'2024:01:01 09:00:00',metadataStatus:'needs review',companion:'not checked'}));
    cap.nativePromise = (plugin, method, options) => {
      if (plugin === 'PhotoBrowser' && method === 'choosePhotos') return Promise.resolve({photos,persisted:false,skipped:0});
      if (plugin === 'PhotoBrowser' && method === 'thumbnail') return Promise.resolve({data:''});
      if (plugin === 'PhotoBrowser' && method === 'requestOriginalAccess') return Promise.resolve({});
      if (plugin === 'PhotoBrowser' && method === 'checkOriginalAccess') return Promise.resolve({results:options.sources.map(source=>({uri:source.uri,state:'original bytes fingerprinted',sha256:'a'.repeat(64)}))});
      if (plugin === 'PhotoBrowser' && method === 'listDraftReviews') return Promise.resolve({items:photos.map((photo,i)=>({reviewId:String(i).padStart(32,'0'),name:photo.name,uri:photo.uri,bytes:150,hasBackupFile:true,backupBytes:100,hasReview:true,suspicious:false,journalEvidence:false}))});
      const reviewed = id => ({reviewId:id,name:photos[Number(id)].name,status:'NO_CHANGE',original:'2024:01:01 09:00:00',corrected:'2026:02:23 09:00:00',zone:'UTC',offset:'+00:00',stagedSize:100,gpsAction:'keep',warnings:[]});
      if (plugin === 'PhotoBrowser' && method === 'reopenDraftReview') return Promise.resolve(reviewed(options.reviewId));
      if (plugin === 'PhotoBrowser' && method === 'prepareBatchReview') { window.__pmeBatchReviewRequested=options.reviewIds; return Promise.resolve({batchId:'a'.repeat(32),reviewToken:'b'.repeat(64),items:options.reviewIds.map(reviewed)}); }
      return original(plugin, method, options);
    };
    [...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Select photos').click();
  })()`);
  const group = `[...document.querySelectorAll('details.photo-group')].find(e=>e.querySelector('summary').textContent.includes('Synthetic dive'))`;
  await waitFor(`!!(${group}) && (${group}).querySelector('summary').textContent.includes('205') && (${group}).querySelectorAll('.photo-tile').length === 96`);
  if (!(await evaluate(`(${group}).textContent.includes('Showing 1–96 of 205') && !!(${group}).querySelector('[aria-label="View details for p000.jpg"]') && !(${group}).querySelector('[aria-label="View details for p096.jpg"]')`))) throw new Error('First thumbnail page differs');
  await evaluate(`([...(${group}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Next')).click()`);
  await waitFor(`!!(${group}).querySelector('[aria-label="View details for p096.jpg"]') && (${group}).querySelectorAll('.photo-tile').length === 96`);
  await evaluate(`([...(${group}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Next')).click()`);
  await waitFor(`!!(${group}).querySelector('[aria-label="View details for p204.jpg"]') && (${group}).querySelectorAll('.photo-tile').length === 13`);
  await evaluate(`(${group}).querySelector('[aria-label="View details for p204.jpg"]').click()`);
  const detail = `document.querySelector('[aria-label="Selected photo details"]')`;
  await waitFor(`!!(${detail})?.textContent.includes('p204.jpg')`);
  await evaluate(`(() => { const select=[...(${detail}).querySelectorAll('label')].find(l=>l.textContent.trim().startsWith('Assignment')).querySelector('select'); Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype,'value').set.call(select,''); select.dispatchEvent(new Event('change',{bubbles:true})); })()`);
  await waitFor(`!![...document.querySelectorAll('details.photo-group')].find(e=>e.querySelector('summary').textContent.includes('Unassigned · 1') && e.textContent.includes('p204.jpg'))`);
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Preview changes & continue').click()");
  const review = `[...document.querySelectorAll('section.panel')].find(e=>e.querySelector('h2')?.textContent==='Review changes')`;
  await waitFor(`(${review}).textContent.includes('205 photo(s)') && (${review}).querySelectorAll('ul.sessions > li').length===100`);
  await evaluate(`([...(${review}).querySelector('[aria-label="Review pages"]').querySelectorAll('button')].find(b=>b.textContent.trim()==='Next')).click()`);
  await waitFor(`(${review}).querySelector('[aria-label="Review pages"]').textContent.includes('101–200 of 205') && (${review}).querySelectorAll('ul.sessions > li').length===100`);
  await evaluate(`(() => { const select=[...(${review}).querySelectorAll('select')].find(s=>[...s.options].some(o=>o.value==='unassigned')); Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype,'value').set.call(select,'unassigned'); select.dispatchEvent(new Event('change',{bubbles:true})); })()`);
  await waitFor(`(${review}).querySelectorAll('ul.sessions > li').length===1 && (${review}).querySelector('ul.sessions > li').textContent.includes('p204.jpg')`);
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check original photo access').click()");
  const access = `[...document.querySelectorAll('section.panel')].find(e=>e.querySelector('h2')?.textContent==='Original photo access')`;
  await waitFor(`!!(${access}).querySelector('[aria-label="Original photo access pages"]') && (${access}).querySelectorAll('ul.sessions > li').length===100`);
  await evaluate(`([...(${access}).querySelector('[aria-label="Original photo access pages"]').querySelectorAll('button')].find(b=>b.textContent.trim()==='Next')).click()`);
  await waitFor(`(${access}).querySelector('[aria-label="Original photo access pages"]').textContent.includes('101–200 of 205') && (${access}).querySelectorAll('ul.sessions > li').length===100`);
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Refresh saved drafts').click()");
  const draft = `[...document.querySelectorAll('section.panel')].find(e=>e.querySelector('h2')?.textContent==='Private draft previews')`;
  await waitFor(`!!(${draft}).querySelector('[aria-label="Saved private drafts pages"]') && (${draft}).querySelectorAll('ul.sessions > li').length===100`);
  const draftRow = name => `[...(${draft}).querySelectorAll('ul.sessions > li')].find(e=>e.textContent.includes('${name}'))`;
  const firstDraft = draftRow('p000.jpg'), secondDraft = draftRow('p100.jpg');
  await evaluate(`([...(${firstDraft}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check again')).click()`);
  await waitFor(`!!(${firstDraft})?.textContent.includes('Original and private copies checked') && !([...(${firstDraft}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check again')).disabled`);
  await evaluate(`(${firstDraft}).querySelector('input[type=checkbox]').click()`);
  await evaluate(`([...(${draft}).querySelector('[aria-label="Saved private drafts pages"]').querySelectorAll('button')].find(b=>b.textContent.trim()==='Next')).click()`);
  await waitFor(`(${draft}).querySelector('[aria-label="Saved private drafts pages"]').textContent.includes('101–200 of 205') && (${draft}).querySelectorAll('ul.sessions > li').length===100`);
  await evaluate(`([...(${secondDraft}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check again')).click()`);
  await waitFor(`!!(${secondDraft})?.textContent.includes('Original and private copies checked') && !([...(${secondDraft}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check again')).disabled`);
  await evaluate(`(${secondDraft}).querySelector('input[type=checkbox]').click()`);
  await evaluate(`([...(${draft}).querySelector('[aria-label="Saved private drafts pages"]').querySelectorAll('button')].find(b=>b.textContent.trim()==='Previous')).click()`);
  await waitFor(`!!(${firstDraft})?.querySelector('input[type=checkbox]')?.checked`);
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Review selected drafts').click()");
  await waitFor("!!document.querySelector('[aria-label=\"Reviewed batch\"]')?.textContent.includes('p000.jpg') && document.querySelector('[aria-label=\"Reviewed batch\"]').textContent.includes('p100.jpg')");
  if (!(await evaluate("window.__pmeBatchReviewRequested.length===2 && window.__pmeBatchReviewRequested.includes('0'.repeat(32)) && window.__pmeBatchReviewRequested.includes('0'.repeat(29)+'100')"))) throw new Error('Cross-page draft selection changed');
  console.log('Paged 205 synthetic photos, reassigned one, and reviewed drafts selected across pages');
} finally { socket.close(); }
