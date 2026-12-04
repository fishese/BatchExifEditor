// Opt-in companion to android-phone-grouped-picker.js. Only DOM controls are mutated.
// The harness validates the isolated APK/PID and provisions three 8x8 JPEGs first.
const env = process.env;
const resume = env.PME_PHONE_PREPARE_UI_RESUME === '1';
const ids = [env.PME_UI_DRAFT_ID, env.PME_UI_SECOND_ID, env.PME_UI_UNASSIGNED_ID];
if (env.PME_PHONE_PREPARE_UI !== '1' || env.PME_PHONE_SELECTION !== 'folder'
    || env.PME_PHONE_TEST_FOLDER !== 'testexif' || ids.some(id => !/^[a-f0-9]{32}$/.test(id || ''))
    || new Set(ids).size !== 3) throw new Error('Use the opt-in grouped phone harness with three distinct synthetic fixtures');
const port = env.PME_UI_CDP_PORT;
if (!/^\d{1,5}$/.test(port || '') || +port < 1 || +port > 65535) throw new Error('Isolated WebView port required');
const names = ids.map(id => `pme-phone-process-${id}.jpg`);
const tree = 'content://com.android.externalstorage.documents/tree/primary%3Atestexif';
const uris = names.map(name => `${tree}/document/${encodeURIComponent(`primary:testexif/${name}`)}`);
const targets = await (await fetch(`http://127.0.0.1:${port}/json`, { signal: AbortSignal.timeout(3000) })).json();
const page = targets.find(target => target.url === 'https://localhost/');
if (!page) throw new Error('Isolated WebView unavailable');
const path = new URL(page.webSocketDebuggerUrl).pathname;
if (!/^\/devtools\/page\/[a-zA-Z0-9_-]+$/.test(path)) throw new Error('Unexpected debugger path');
const socket = new WebSocket(`ws://127.0.0.1:${port}${path}`);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let sequence = 0;
const pending = new Map();
socket.onmessage = event => {
  const message = JSON.parse(event.data);
  const request = pending.get(message.id);
  if (!request) return;
  pending.delete(message.id); clearTimeout(request.timer);
  if (message.error || message.result?.exceptionDetails) request.reject(new Error('UI evaluation failed'));
  else request.resolve(message.result.result.value);
};
function evaluate(expression) {
  return new Promise((resolve, reject) => {
    const id = ++sequence;
    const timer = setTimeout(() => { pending.delete(id); reject(new Error('UI evaluation timed out')); }, 10_000);
    pending.set(id, { resolve, reject, timer });
    socket.send(JSON.stringify({ id, method: 'Runtime.evaluate', params: { expression, returnByValue: true } }));
  });
}
async function wait(expression, detail) {
  for (let i = 0; i < 150; i++) {
    if (await evaluate(expression)) return;
    await new Promise(resolve => setTimeout(resolve, 300));
  }
  throw new Error(detail);
}
async function check(expression, detail) {
  if (!await evaluate(expression)) throw new Error(detail);
}
const button = text => `[...document.querySelectorAll('button')].find(b=>b.textContent.trim()===${JSON.stringify(text)})`;
async function click(text) {
  await wait(`(${button(text)})?.disabled===false`, `Unavailable UI button: ${text}`);
  await evaluate(`(${button(text)}).click()`);
}
const labelControl = (text, root = 'document') => `[...(${root}).querySelectorAll('label')].find(l=>l.textContent.trim().startsWith(${JSON.stringify(text)}))?.querySelector('input,textarea,select')`;
async function set(text, value, root) {
  const control = labelControl(text, root);
  await check(`!!(${control})`, `Missing UI field: ${text}`);
  await evaluate(`(() => { const e=${control}; const proto=e.tagName==='SELECT'?HTMLSelectElement.prototype:e.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
    Object.getOwnPropertyDescriptor(proto,'value').set.call(e,${JSON.stringify(value)});
    e.dispatchEvent(new Event(e.tagName==='SELECT'?'change':'input',{bubbles:true})); })()`);
}
const saved = "JSON.parse(localStorage.getItem('pme.batch.v1'))";
const session = "JSON.parse(localStorage.getItem('pme.sessions.v1') || '[]')";
const review = `(${button('Preview changes & continue')}).closest('section')`;
const privatePanel = `(${button('Refresh saved drafts')}).closest('section')`;
const inventory = `[...(${privatePanel}).querySelectorAll('li')].filter(r=>[...r.querySelectorAll('button')].some(b=>b.textContent==='Remove private copies'))`;
try {
  if (!resume) {
    await check(`(${saved})?.folderUri===${JSON.stringify(tree)} && !(${saved}).photoUris
    && ${session}.length===0 && !localStorage.getItem('pme.sourceMutation.v1')
    && Object.values((${saved}).moves || {}).every(v=>v==='')
    && ${JSON.stringify(uris)}.every(uri=>(${saved}).sources.filter(s=>s.uri===uri).length===1)`, 'Fresh testexif selection without sessions or assignments required');
  await click('Refresh saved drafts');
  await wait(`(${button('Refresh saved drafts')})?.disabled===false`, 'Draft inventory did not finish loading');
  await check(`(${privatePanel}).querySelectorAll('li').length===0 && !(${privatePanel}).textContent.includes('Could not refresh private drafts.')`, 'Start with no private drafts, write records or incomplete preparations');
  await click('Add session manually');
  // No start/duration: there are no time windows, so other folder photos gain no suggestions.
  await set('Site or session name', `Synthetic acceptance ${ids[0]}`, "document.querySelector('#session-editor')");
  await set('Latitude', '-12.345678', "document.querySelector('#session-editor')");
  await set('Longitude', '-45.123456', "document.querySelector('#session-editor')");
  await set('Description', 'Synthetic phone UI test', "document.querySelector('#session-editor')");
  await click('Add session');
    await wait(`${session}.length===1 && ${session}[0].origin.sourceType==='manual' && !${session}[0].start.localWallTime`, 'Manual session was not saved');
  } else {
    await check(`(${saved})?.folderUri===${JSON.stringify(tree)} && !(${saved}).photoUris
      && ${session}.length===1 && ${session}[0].site===${JSON.stringify(`Synthetic acceptance ${ids[0]}`)}
      && ${session}[0].origin.sourceType==='manual' && !${session}[0].start.localWallTime
      && !localStorage.getItem('pme.sourceMutation.v1')
      && Object.entries((${saved}).moves || {}).filter(([,v])=>v!=='').every(([uri])=>${JSON.stringify(uris.slice(0,2))}.includes(uri))`,
      'Resume requires the same isolated synthetic session and no unrelated assignments');
  }
  const key = await evaluate(`JSON.stringify([${session}[0].origin.sourceType,${session}[0].origin.sourceId || '',${session}[0].origin.recordId])`);
  for (const name of names.slice(0, 2)) {
    const previous = `[...document.querySelectorAll('.photo-group [aria-label$="photo pages"] button')].find(b=>b.textContent==='Previous' && !b.disabled)`;
    for (let page = 0; await evaluate(`!!(${previous})`); page++) {
      if (page >= 100) throw new Error('Could not reset photo pagination');
      const before = await evaluate("[...document.querySelectorAll('.photo-tile span[title]')].map(s=>s.textContent).join('|')");
      await evaluate(`(${previous}).click()`);
      await wait(`[...document.querySelectorAll('.photo-tile span[title]')].map(s=>s.textContent).join('|')!==${JSON.stringify(before)}`, 'Photo page did not go back');
    }
    const tile = `[...document.querySelectorAll('.photo-tile')].find(b=>b.querySelector('span[title]')?.textContent===${JSON.stringify(name)})`;
    for (let page = 0; !await evaluate(`!!(${tile})`); page++) {
      if (page >= 100) throw new Error('Synthetic tile not found within safe pagination limit');
      const next = `[...document.querySelectorAll('.photo-group [aria-label$="photo pages"] button')].find(b=>b.textContent==='Next' && !b.disabled)`;
      await check(`!!(${next})`, 'Synthetic tile unavailable');
      const before = await evaluate("[...document.querySelectorAll('.photo-tile span[title]')].map(s=>s.textContent).join('|')");
      await evaluate(`(${next}).click()`);
      await wait(`[...document.querySelectorAll('.photo-tile span[title]')].map(s=>s.textContent).join('|')!==${JSON.stringify(before)}`, 'Photo page did not advance');
    }
    await evaluate(`(${tile}).click()`);
    await wait(`document.querySelector('[aria-label="Selected photo details"] strong')?.textContent===${JSON.stringify(name)}`, 'Wrong photo details');
    await set('Assignment', key, "document.querySelector('[aria-label=\"Selected photo details\"]')");
  }
  const onlyTwo = `(() => { const moves=(${saved}).moves || {}; const assigned=Object.entries(moves).filter(([,v])=>v!=='');
    return assigned.length===2 && ${JSON.stringify(uris.slice(0, 2))}.every(uri=>moves[uri]===${JSON.stringify(key)}); })()`;
  await wait(onlyTwo, 'Only the two named synthetic documents may be assigned');
  await set('Camera clock error in seconds', '10');
  await set('Batch site IANA timezone', 'Asia/Singapore');
  const confirmation = labelControl('I confirm this timezone applies to the selected photos');
  await evaluate(`(${confirmation}).click()`);
  await click('Resolve photo offsets');
  await wait(`(${button('Resolve photo offsets')})?.disabled===false && document.querySelector('[aria-label="Selected photo details"]')?.textContent.includes('Site offset (Asia/Singapore): UTC+08:00.')`, 'Offsets did not resolve');
  await click('Preview changes & continue');
  await set('Show photos', 'assigned');
  await wait(`(${review}).querySelectorAll('li').length===2 && ${JSON.stringify(names.slice(0, 2))}.every(name=>[...(${review}).querySelectorAll('li strong')].some(s=>s.textContent===name))`, 'Snapshot must assign exactly the two named photos');
  await check(onlyTwo, 'Unexpected folder assignments before fingerprinting');
  await click('Check original photo access');
  await wait(`(${button('Check original photo access')})?.disabled===false`, 'Original access did not complete');
  await check(onlyTwo, 'Unexpected folder assignments before preparation');
  await click('Prepare drafts for assigned photos');
  await wait(`document.body.textContent.includes('Draft preparation finished. Review each photo below.') && (${button('Prepare drafts for assigned photos')})?.disabled===false`, 'Draft preparation did not finish');
  await check(`(${inventory}).length===2 && ${JSON.stringify(names.slice(0, 2))}.every(name=>(${inventory}).some(r=>r.querySelector('strong')?.textContent===name && r.textContent.includes('Saved draft')))`, 'Exactly two saved private drafts required; no incomplete or other preparations allowed');
  for (const name of names.slice(0, 2)) {
    const row = `(${inventory}).find(r=>r.querySelector('strong')?.textContent===${JSON.stringify(name)})`;
    await evaluate(`[...(${row}).querySelectorAll('button')].find(b=>b.textContent==='Check again').click()`);
    await wait(`(${row}).textContent.includes('Original and private copies checked')`, 'Prepared copies did not independently reopen');
    await check(`${JSON.stringify(['Prepared EXIF capture time: 2026:02:23 23:59:55.123', 'Asia/Singapore', '+08:00', 'EXIF GPS: Replace with -12.345678, -45.123456', 'Other location fields may still show earlier values.', 'XMP description: Synthetic phone UI test', 'Filename: keep existing'])}.every(t=>(${row}).textContent.includes(t))`, 'Prepared metadata differs from real UI request');
  }
  await check(`${onlyTwo} && !localStorage.getItem('pme.sourceMutation.v1') && !document.querySelector('[aria-label="Batch results"]')`, 'Preparation must leave no write operation or extra assignment');
  console.log('Passed real manual-session, exact two-photo assignment, review, original access, Prepare drafts and reopened metadata checks. Third synthetic JPEG and all other folder photos remain unassigned; Apply was never clicked.');
} finally {
  for (const request of pending.values()) clearTimeout(request.timer);
  socket.close();
}
