// Checks a uniquely named synthetic draft on an explicitly targeted emulator.
const fixture = process.env.PME_UI_DRAFT_ID;
if (!/^[a-f0-9]{32}$/.test(fixture || '')) throw new Error('Select a synthetic fixture');
const prefix = process.env.PME_UI_DRAFT_PREFIX || 'pme-ui';
if (!['pme-ui', 'pme-phone-process'].includes(prefix)) throw new Error('Invalid fixture prefix');
const expectedTime = prefix === 'pme-ui' ? '2025:04:13 08:59:50.123' : '2026:02:23 23:59:55.123';
const currentTime = prefix === 'pme-ui' ? '2025:04:13 09:00:00' : '2026:02:24 00:00:05';
const expectedDescription = prefix === 'pme-ui' ? 'Synthetic UI recovery' : 'Synthetic phone UI test';
const targets = await (await fetch('http://127.0.0.1:9225/json')).json();
const page = targets.find(target => target.url === 'https://localhost/');
if (!page) throw new Error('App WebView unavailable');
const socket = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let counter = 0;
function evaluate(expression) {
  return new Promise((resolve, reject) => {
    const id = ++counter;
    const listener = event => {
      const message = JSON.parse(event.data);
      if (message.id !== id) return;
      socket.removeEventListener('message', listener);
      if (message.error || message.result?.exceptionDetails) reject(new Error(JSON.stringify(message.error || message.result.exceptionDetails)));
      else resolve(message.result.result.value);
    };
    socket.addEventListener('message', listener);
    socket.send(JSON.stringify({ id, method: 'Runtime.evaluate', params: { expression, returnByValue: true } }));
  });
}
async function waitFor(expression) {
  for (let i = 0; i < 60; i++) {
    if (await evaluate(expression)) return;
    await new Promise(resolve => setTimeout(resolve, 500));
  }
  throw new Error('Batch review did not reach the expected state');
}
try {
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Refresh saved drafts').click()");
  const row = `[...document.querySelectorAll('li')].find(e=>e.textContent.includes('${prefix}-${fixture}.jpg') && e.textContent.includes('Saved draft'))`;
  await waitFor(`!!(${row})?.textContent.includes('Saved draft')`);
  await evaluate(`([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check again')).click()`);
  await waitFor(`!!(${row})?.textContent.includes('Original and private copies checked') && !([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check again')).disabled`);
  await evaluate(`(${row}).querySelector('input[type=checkbox]').click()`);
  await waitFor("![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Review selected drafts').disabled");
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Review selected drafts').click()");
  await waitFor("!!document.querySelector('[aria-label=\"Reviewed batch\"]')");
  const text = await evaluate("document.querySelector('[aria-label=\"Reviewed batch\"]').textContent");
  for (const part of [`${prefix}-${fixture}.jpg`, `Prepared EXIF capture time: ${expectedTime}`, currentTime, 'Before this edit, location: not found', 'Before this edit, EXIF description: not found', 'Before this edit, XMP description: not found', `XMP description: ${expectedDescription}`, 'JPEG and ORF filenames stay the same', 'No file modification-time correction is planned'])
    if (!text.includes(part)) throw new Error(`Batch detail missing: ${part}`);
  if (!await evaluate(`document.body.innerText.includes('Editing is not enabled in this build. Apply is unavailable.') && ![...document.querySelectorAll('button')].some(button => button.textContent.trim() === 'Apply reviewed edits')`))
    throw new Error('Preview build must show the native reason and offer no Apply action');
  await evaluate(`(${row}).querySelector('input[type=checkbox]').click()`);
  await waitFor("!document.querySelector('[aria-label=\"Reviewed batch\"]')");
  console.log('Selected batch details rendered and cleared when selection changed');
} finally { socket.close(); }
