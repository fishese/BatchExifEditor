// Exercises only synthetic sessions and bridge responses on the dedicated date-test AVD.
import { execFileSync } from 'node:child_process';
import { setTimeout as delay } from 'node:timers/promises';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, PME_UI_CDP_PORT: port } = process.env;
if (!adb || serial !== 'emulator-5602' || !/^\d{1,5}$/.test(port || '')) throw new Error('Dedicated date-test emulator and CDP port required');
const avd = execFileSync(adb, ['-s', serial, 'emu', 'avd', 'name'], { encoding: 'utf8', timeout: 10000 }).split(/\r?\n/)[0].trim();
if (avd !== 'pme-date-qa') throw new Error('Unexpected emulator; refusing to touch application state');

let page;
for (let attempt = 0; attempt < 60 && !page; attempt++) {
  try {
    const targets = await (await fetch(`http://127.0.0.1:${port}/json`, { signal: AbortSignal.timeout(1000) })).json();
    page = targets.find(target => target.url === 'https://localhost/');
  } catch { /* The isolated WebView may still be starting. */ }
  if (!page) await delay(250);
}
if (!page) throw new Error('Isolated test WebView unavailable');
const socket = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let counter = 0; const pending = new Map();
socket.onmessage = event => {
  const message = JSON.parse(event.data), callbacks = pending.get(message.id);
  if (!callbacks) return;
  pending.delete(message.id);
  if (message.error || message.result?.exceptionDetails) callbacks.reject(new Error(JSON.stringify(message.error || message.result.exceptionDetails)));
  else callbacks.resolve(message.result);
};
const send = (method, params = {}) => new Promise((resolve, reject) => { const id = ++counter; pending.set(id, { resolve, reject }); socket.send(JSON.stringify({ id, method, params })); });
const evaluate = async expression => (await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true })).result.value;
const waitFor = async (expression, detail) => {
  for (let i = 0; i < 150; i++) { try { if (await evaluate(expression)) return; } catch { /* WebView may be navigating. */ } await delay(200); }
  throw new Error(detail);
};
const click = text => evaluate(`[...document.querySelectorAll('button')].find(b => b.textContent.trim() === ${JSON.stringify(text)})?.click()`);
const select = (label, expression) => evaluate(`(() => {const l=[...document.querySelectorAll('label')].find(x=>x.textContent.trim().startsWith(${JSON.stringify(label)})); const s=l?.querySelector('select'); if(!s) throw Error('Missing select'); const v=${expression}; Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype,'value').set.call(s,v); s.dispatchEvent(new Event('change',{bubbles:true}));})()`);
const input = (label, value) => evaluate(`(() => {const l=[...document.querySelectorAll('label')].find(x=>x.textContent.trim().startsWith(${JSON.stringify(label)}));const e=l?.querySelector('input');if(!e)throw Error('Missing input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('input',{bubbles:true}));})()`);
const mock = (changed, changedPhotoDate = false) => evaluate(`(() => {
  const cap=window.Capacitor, original=cap.nativePromise.bind(cap);
  window.__pmeRequests=[];
  const photos=[
    {uri:'content://pme-date/outlier',name:'outlier.jpg',size:100,modified:42,captureTime:'2023:12:31 08:00:00',metadataStatus:'needs review',companion:'not checked'},
    {uri:'content://pme-date/photo1',name:'photo1.jpg',size:101,modified:42,captureTime:${JSON.stringify(changed ? '2024:01:01 09:20:00' : '2024:01:01 09:10:00')},subseconds:'123',metadataStatus:'needs review',companion:'not checked'},
    {uri:'content://pme-date/photo2',name:'photo2.jpg',size:102,modified:42,captureTime:${JSON.stringify(changedPhotoDate ? '2024:01:03 09:30:00' : '2024:01:02 09:30:00')},metadataStatus:'needs review',companion:'not checked'}
  ];
  cap.nativePromise=(plugin,method,options)=>{
    if(plugin==='PhotoBrowser' && (method==='choosePhotos' || method==='resumePhotos')) return Promise.resolve({photos,persisted:true,skipped:0});
    if(plugin==='PhotoBrowser' && method==='thumbnail') return Promise.resolve({data:''});
    if(plugin==='PhotoBrowser' && method==='forgetPhotos') return Promise.resolve({});
    if(plugin==='PhotoBrowser' && method==='resolveWallTime') return Promise.resolve({status:'unique',candidates:[{epochMillis:Date.parse(options.wallTime+'Z')-8*3600000,offsetMinutes:480}]});
    if(plugin==='PhotoBrowser' && method==='requestOriginalAccess') return Promise.resolve({});
    if(plugin==='PhotoBrowser' && method==='checkOriginalAccess') return Promise.resolve({results:options.sources.map(source=>({uri:source.uri,state:'original bytes fingerprinted',sha256:'a'.repeat(64)}))});
    if(plugin==='PhotoBrowser' && method==='prepareDraftReview') {
      window.__pmeRequests.push(options);
      return Promise.resolve({status:'MATCHES_DRAFT',original:options.original,corrected:options.expectedCorrected,subseconds:options.subseconds,zone:options.zone,offset:'+08:00',gpsAction:options.gpsAction,description:options.description,stagedSize:100,warnings:[]});
    }
    if(plugin==='PhotoBrowser' && method==='listDraftReviews') return Promise.resolve({items:[]});
    return original(plugin,method,options);
  };
})()`);
const resume = async (changed, changedPhotoDate = false) => {
  await waitFor(`!![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Resume saved photos')`, 'Saved photo selection unavailable');
  await mock(changed, changedPhotoDate);
  await click('Resume saved photos');
  await waitFor(`document.body.textContent.includes('Saved photos rescanned')`, 'Saved photos did not resume');
};

try {
  await send('Page.enable');
  await evaluate(`localStorage.clear();localStorage.setItem('pme.sessions.v1',JSON.stringify([
    {origin:{sourceType:'manual',recordId:'first'},site:'Synthetic first dive',start:{basis:'local_unverified',localWallTime:'2026-02-23T09:00:00'},durationSeconds:3600,gps:null,description:''},
    {origin:{sourceType:'manual',recordId:'second'},site:'Synthetic second dive',start:{basis:'local_unverified',localWallTime:'2026-02-24T09:00:00'},durationSeconds:3600,gps:null,description:''}
  ]))`);
  await send('Page.reload');
  await waitFor(`document.body.textContent.includes('Synthetic first dive')`, 'Synthetic sessions did not load');
  await mock(false); await click('Select photos');
  await waitFor(`document.body.textContent.includes('Date shift: +785 day(s)')`, 'Automatic earliest-day shift was not shown');
  await waitFor(`(() => {const z=Intl.DateTimeFormat().resolvedOptions().timeZone;const e=[...document.querySelectorAll('label')].find(l=>l.textContent.trim().startsWith('Batch site IANA timezone'))?.querySelector('input');return !!z && e?.value===z && localStorage.getItem('pme.preferredZone')===null;})()`, 'Device timezone was not suggested without saving a preference');
  await evaluate(`(() => {const e=[...document.querySelectorAll('label')].find(l=>l.textContent.includes('I confirm this timezone applies')).querySelector('input');e.click();})()`);
  await input('Batch site IANA timezone', 'Asia/Tokyo');
  await click('Use device timezone');
  await waitFor(`(() => {const z=Intl.DateTimeFormat().resolvedOptions().timeZone;const e=[...document.querySelectorAll('label')].find(l=>l.textContent.trim().startsWith('Batch site IANA timezone')).querySelector('input');const c=[...document.querySelectorAll('label')].find(l=>l.textContent.includes('I confirm this timezone applies')).querySelector('input');return e.value===z && localStorage.getItem('pme.preferredZone')===z && !c.checked;})()`, 'Device timezone button did not persist the chosen timezone and clear confirmation');
  await select('Align photo dates', `'paired'`);
  await waitFor(`document.body.textContent.includes('Choose a photo and a dive with available dates') && [...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Preview changes & continue').disabled`, 'Incomplete pairing did not block review');
  await select('Photo day', `'content://pme-date/photo1'`);
  await select('Dive day', `[...s.options].find(o=>o.textContent.includes('Synthetic first dive')).value`);
  await waitFor(`document.body.textContent.includes('Date shift: +784 day(s)') && ![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Preview changes & continue').disabled`, 'Explicit pair did not update the day shift');
  // Fit the synthetic groups on the emulator viewport while exercising the real
  // Android WebView pointer handling. The bridge remains mocked; no files change.
  await evaluate(`(() => {const container=document.querySelector('.photo-groups');container.style.zoom='0.6';container.scrollIntoView({block:'center'});})()`);
  const dragPhoto = async (photoName, destination) => {
    const points = await evaluate(`(() => {
      const tile=document.querySelector('[aria-label="View details for ${photoName}"]');
      const handle=tile?.closest('.photo-card')?.querySelector('.photo-drag-handle');
      const group=[...document.querySelectorAll('[data-photo-group]')].find(g=>g.querySelector('summary')?.textContent.includes(${JSON.stringify(destination)}));
      const target=group?.querySelector('summary');
      if(!handle || !target)throw Error('Missing synthetic drag source or target');
      const center=e=>{const r=e.getBoundingClientRect();return {x:r.left+r.width/2,y:r.top+r.height/2}};
      return {start:center(handle),end:center(target),width:innerWidth,height:innerHeight};
    })()`);
    for (const point of [points.start, points.end]) if (point.x < 0 || point.y < 0 || point.x >= points.width || point.y >= points.height) throw new Error('Synthetic drag target is outside the test viewport');
    await send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[points.start]});
    await send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[points.end]});
    await delay(100);
    await send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]});
    await waitFor(`(() => {const group=[...document.querySelectorAll('[data-photo-group]')].find(g=>g.querySelector('summary')?.textContent.includes(${JSON.stringify(destination)}));return !!group?.querySelector('[aria-label="View details for ${photoName}"]');})()`, 'Touch drag did not reassign the synthetic photo');
  };
  await dragPhoto('photo1.jpg', 'Synthetic second dive');
  await dragPhoto('photo1.jpg', 'Synthetic first dive');
  await click('Undo assignment');
  await waitFor(`(() => {const group=[...document.querySelectorAll('[data-photo-group]')].find(g=>g.querySelector('summary')?.textContent.includes('Synthetic second dive'));return !!group?.querySelector('[aria-label="View details for photo1.jpg"]');})()`, 'Undo did not restore the previous assignment');
  await click('Redo assignment');
  await waitFor(`(() => {const group=[...document.querySelectorAll('[data-photo-group]')].find(g=>g.querySelector('summary')?.textContent.includes('Synthetic first dive'));return !!group?.querySelector('[aria-label="View details for photo1.jpg"]');})()`, 'Redo did not restore the later assignment');
  await evaluate(`document.querySelector('[aria-label="View details for photo1.jpg"]').click()`);
  await waitFor(`!![...document.querySelectorAll('label')].find(l=>l.textContent.trim().startsWith('Assignment'))`, 'Synthetic photo details did not open');
  await select('Assignment', `JSON.stringify(['manual','','second'])`);
  await select('Dive day', `''`);
  await waitFor(`document.body.textContent.includes('Choose a photo and a dive with available dates') && [...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Preview changes & continue').disabled`, 'Incomplete pairing did not block a manually assigned photo');
  await select('Dive day', `[...s.options].find(o=>o.textContent.includes('Synthetic first dive')).value`);
  await waitFor(`[...document.querySelectorAll('label')].find(l=>l.textContent.trim().startsWith('Assignment')).querySelector('select').value===JSON.stringify(['manual','','second'])`, 'Manual assignment was not retained after completing the pair');
  await click('Preview changes & continue');
  await waitFor(`!![...document.querySelectorAll('h2')].find(h=>h.textContent.trim()==='Original photo access')`, 'Review snapshot did not appear');
  await select('Photo day', `'content://pme-date/photo2'`);
  await waitFor(`document.body.textContent.includes('Date shift: +783 day(s)') && ![...document.querySelectorAll('h2')].find(h=>h.textContent.trim()==='Original photo access')`, 'Pairing change did not invalidate the prior review');
  await select('Photo day', `'content://pme-date/photo1'`);
  await waitFor(`document.body.textContent.includes('Date shift: +784 day(s)')`, 'Reference photo could not be restored');
  await evaluate(`([...document.querySelectorAll('details')].find(d=>d.querySelector('summary')?.textContent.trim()==='Estimate from an anchor photo')).open=true`);
  await waitFor(`!![...document.querySelectorAll('label')].find(l=>l.textContent.trim().startsWith('Anchor photo'))`, 'Anchor selector did not open');
  await select('Anchor photo', `'content://pme-date/photo1'`);
  await input('Actual local time', '2026-02-23 09:09:23');
  await waitFor(`document.body.textContent.includes('Estimated additional camera error: 37 seconds')`, 'Anchor estimate differed');
  await click('Use this estimate');
  await waitFor(`[...document.querySelectorAll('label')].find(l=>l.textContent.trim().startsWith('Camera clock error in seconds')).querySelector('input').value==='37'`, 'Anchor correction was not applied');
  await waitFor(`JSON.parse(localStorage.getItem('pme.batch.v1')||'{}').anchorClock?.baseline==='2024-01-01T09:10:00.123'`, 'Anchor evidence was not saved');
  await input('Batch site IANA timezone', 'Asia/Singapore');
  await evaluate(`(() => {for(const text of ['I have checked the imported local session times','I confirm this timezone applies to the selected photos']){const e=[...document.querySelectorAll('label')].find(l=>l.textContent.includes(text)).querySelector('input');if(!e.checked)e.click();}})()`);
  await waitFor(`![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Resolve photo offsets').disabled`, 'Timezone confirmation was not accepted');
  await click('Resolve photo offsets'); await delay(300);
  await waitFor(`document.body.textContent.includes('Site offset (Asia/Singapore): UTC+08:00')`, 'Synthetic offsets were not resolved');
  await click('Preview changes & continue');
  await waitFor(`!![...document.querySelectorAll('h2')].find(h=>h.textContent.trim()==='Original photo access')`, 'Corrected review did not appear');
  await click('Check original photo access');
  await waitFor(`(document.body.textContent.match(/Original bytes read and fingerprinted/g)||[]).length===3`, 'Synthetic source fingerprints did not complete');
  await click('Prepare drafts for assigned photos');
  await waitFor(`document.body.textContent.includes('Draft preparation finished') && window.__pmeRequests.length===2`, 'Corrected draft requests did not complete');
  const requests = await evaluate(`window.__pmeRequests.map(r=>({name:r.name,expectedCorrected:r.expectedCorrected,cameraErrorSeconds:r.cameraErrorSeconds,subseconds:r.subseconds,selectedOffsetMinutes:r.selectedOffsetMinutes}))`);
  const expectedError = -784 * 86400 + 37;
  if (requests.length !== 2 || !requests.some(r=>r.name==='photo1.jpg' && r.expectedCorrected==='2026:02:23 09:09:23' && r.subseconds==='123' && r.cameraErrorSeconds===expectedError && r.selectedOffsetMinutes===480)
      || !requests.some(r=>r.name==='photo2.jpg' && r.expectedCorrected==='2026:02:24 09:29:23' && r.cameraErrorSeconds===expectedError && r.selectedOffsetMinutes===480))
    throw new Error('Draft bridge requests do not match the paired date and residual clock correction');
  await select('Assignment', `JSON.stringify(['manual','','first'])`);
  await evaluate(`document.querySelector('.session-clock').open=true`);
  await evaluate(`(() => {for (const [index,value] of [[0,'60'],[1,'-30']]) {const e=document.querySelectorAll('.session-clock input')[index];Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,value);e.dispatchEvent(new Event('input',{bubbles:true}));}})()`);
  await waitFor(`document.querySelector('[aria-label="Selected photo details"]').textContent.includes('2026-02-23T09:09:00.123')`, 'First session override did not affect its assigned photo');
  await evaluate(`(() => {const e=[...document.querySelectorAll('label')].find(l=>l.textContent.includes('I confirm this timezone applies to the selected photos')).querySelector('input');if(!e.checked)e.click();})()`);
  await waitFor(`![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Resolve photo offsets').disabled`, 'Timezone confirmation was not renewed for session overrides');
  await click('Resolve photo offsets');
  await waitFor(`document.body.textContent.includes('Site offset (Asia/Singapore): UTC+08:00')`, 'Session override offset did not resolve');
  await click('Preview changes & continue');
  await waitFor(`!![...document.querySelectorAll('h2')].find(h=>h.textContent.trim()==='Original photo access')`, 'Session override review did not appear');
  await click('Check original photo access');
  await waitFor(`(document.body.textContent.match(/Original bytes read and fingerprinted/g)||[]).length===3`, 'Session override source checks did not complete');
  await click('Prepare drafts for assigned photos');
  await waitFor(`window.__pmeRequests.length===4 && document.body.textContent.includes('Draft preparation finished')`, 'Session override draft requests did not complete');
  const sessionRequests = await evaluate(`window.__pmeRequests.slice(2).map(r=>({name:r.name,expectedCorrected:r.expectedCorrected,cameraErrorSeconds:r.cameraErrorSeconds,subseconds:r.subseconds}))`);
  if (!sessionRequests.some(r=>r.name==='photo1.jpg' && r.expectedCorrected==='2026:02:23 09:09:00' && r.subseconds==='123' && r.cameraErrorSeconds===-784*86400+60)
      || !sessionRequests.some(r=>r.name==='photo2.jpg' && r.expectedCorrected==='2026:02:24 09:30:30' && r.cameraErrorSeconds===-784*86400-30))
    throw new Error('Distinct session corrections did not reach the draft bridge');
  await send('Page.reload'); await resume(true);
  await waitFor(`[...document.querySelectorAll('label')].find(l=>l.textContent.trim().startsWith('Camera clock error in seconds')).querySelector('input').value==='0'`, 'Changed anchor timestamp did not clear the stale estimate');
  await waitFor(`document.body.textContent.includes('Date shift: +784 day(s)')`, 'Saved date pairing did not resume');
  await input('Camera clock error in seconds', '40');
  await select('Photo day', `'content://pme-date/photo2'`);
  await waitFor(`document.body.textContent.includes('Date shift: +783 day(s)') && [...document.querySelectorAll('label')].find(l=>l.textContent.trim().startsWith('Camera clock error in seconds')).querySelector('input').value==='40'`, 'Manual residual clock correction did not survive pairing change');
  await waitFor(`JSON.parse(localStorage.getItem('pme.batch.v1')||'{}').datePairing?.photoDate==='2024-01-02'`, 'Date-pair evidence was not persisted');
  await evaluate(`const s=JSON.parse(localStorage.getItem('pme.sessions.v1'));s[0].start.localWallTime='2026-02-25T09:00:00';localStorage.setItem('pme.sessions.v1',JSON.stringify(s))`);
  await send('Page.reload'); await resume(true);
  await waitFor(`document.body.textContent.includes('Select a reference again if its date changed') && [...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Preview changes & continue').disabled`, 'Changed dive date did not invalidate saved pairing');
  await evaluate(`const sessions=JSON.parse(localStorage.getItem('pme.sessions.v1'));sessions[0].start.localWallTime='2026-02-23T09:00:00';localStorage.setItem('pme.sessions.v1',JSON.stringify(sessions));const batch=JSON.parse(localStorage.getItem('pme.batch.v1'));delete batch.datePairing.photoDate;localStorage.setItem('pme.batch.v1',JSON.stringify(batch))`);
  await send('Page.reload'); await resume(true);
  await waitFor(`document.body.textContent.includes('Select a reference again if its date changed') && [...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Preview changes & continue').disabled`, 'Missing saved reference-date evidence did not block review');
  await select('Photo day', `'content://pme-date/photo2'`);
  await waitFor(`document.body.textContent.includes('Date shift: +783 day(s)')`, 'Missing reference evidence could not be reselected');
  await send('Page.reload'); await resume(true, true);
  await waitFor(`document.body.textContent.includes('Select a reference again if its date changed') && [...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Preview changes & continue').disabled`, 'Changed photo date did not invalidate saved pairing');
  console.log('Synthetic Android UI verified touchscreen reassignment, undo/redo, pairing, session-specific draft corrections, persistence, stale references, and anchor invalidation.');
} finally { socket.close(); }
