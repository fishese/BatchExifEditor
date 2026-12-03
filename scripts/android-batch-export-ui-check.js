// Opens the Android save dialog for one uniquely named synthetic emulator batch.
const first = process.env.PME_UI_DRAFT_ID, second = process.env.PME_UI_SECOND_ID;
if (!/^[a-f0-9]{32}$/.test(first || '') || !/^[a-f0-9]{32}$/.test(second || '') || first === second) throw new Error('Select two synthetic fixtures');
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
async function waitFor(expression) { for (let i = 0; i < 100; i++) { if (await evaluate(expression)) return; await new Promise(resolve => setTimeout(resolve, 300)); } throw new Error('Export screen did not reach the expected state'); }
try {
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check saved batches').click()");
  const section = `document.querySelector('[aria-label="Saved batches"]')`;
  const batch = `[...(${section}).querySelectorAll('details')].find(e=>e.textContent.includes('pme-ui-${first}.jpg') && e.textContent.includes('pme-ui-${second}.jpg'))`;
  await waitFor(`!!(${section}) && !!(${batch})`);
  if (!(await evaluate(`(${section}).textContent.includes('filenames, planned capture times, locations, descriptions and photo fingerprints')`))) throw new Error('Report privacy notice missing');
  await evaluate(`(${batch}).querySelector('summary').click()`);
  await evaluate(`([...(${batch}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Export batch report')).click()`);
  console.log('Opened report save dialog after displaying the privacy notice');
} finally { socket.close(); }
