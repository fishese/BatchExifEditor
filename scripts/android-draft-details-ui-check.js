// Checks a uniquely named synthetic emulator draft created by DraftUiFixtureInstrumentedTest.
const id = process.env.PME_UI_DRAFT_ID;
if (!/^[a-f0-9]{32}$/.test(id || '')) throw new Error('Select a synthetic fixture');
const targets = await (await fetch('http://127.0.0.1:9225/json')).json();
const page = targets.find(target => target.url === 'https://localhost/');
if (!page) throw new Error('App WebView unavailable');
const socket = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let idCounter = 0;
function evaluate(expression) {
  return new Promise((resolve, reject) => {
    const id = ++idCounter;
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
  throw new Error('Draft screen did not reach the expected state');
}
try {
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Refresh saved drafts').click()");
  const row = `[...document.querySelectorAll('li')].find(e=>e.textContent.includes('pme-ui-${id}.jpg'))`;
  await waitFor(`!!(${row})?.textContent.includes('Saved draft')`);
  await evaluate(`([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check again')).click()`);
  await waitFor(`!!(${row})?.textContent.includes('Original and private copies checked')`);
  const text = await evaluate(`(${row}).textContent`);
  const size = /Original backup file: (\d+) bytes/.exec(text);
  if (!size || Number(size[1]) <= 0) throw new Error('Backup file size missing');
  if (!(await evaluate(`document.body.textContent.includes('Original backup files: ${size[1]} bytes')`))) throw new Error('Backup storage total differs');
  for (const part of ['Original camera time: 2025:04:13 09:00:00.123', 'Prepared EXIF capture time: 2025:04:13 08:59:50.123', 'EXIF GPS: Keep existing', 'XMP description: Synthetic UI recovery', 'Filename: keep existing']) {
    if (!text.includes(part)) throw new Error(`Prepared detail missing: ${part}`);
  }
  console.log('Prepared time, location, description and filename details rendered');
} finally { socket.close(); }
