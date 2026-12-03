// Reopens a confirmed synthetic emulator batch, then restores its test photo.
const fixture = process.env.PME_UI_DRAFT_ID;
if (!/^[a-f0-9]{32}$/.test(fixture || '')) throw new Error('Select a synthetic fixture');
const targets = await (await fetch('http://127.0.0.1:9225/json')).json();
const page = targets.find(target => target.url === 'https://localhost/');
if (!page) throw new Error('App WebView unavailable');
const socket = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let counter = 0, dialogs = 0; const pending = new Map();
socket.onmessage = event => {
  const message = JSON.parse(event.data);
  if (message.method === 'Page.javascriptDialogOpening') {
    if (!message.params.message.includes('Restore the saved original')) throw new Error('Unexpected confirmation');
    dialogs++; send('Page.handleJavaScriptDialog', { accept: true }).catch(() => {});
  }
  if (message.id && pending.has(message.id)) {
    const { resolve, reject } = pending.get(message.id); pending.delete(message.id);
    if (message.error || message.result?.exceptionDetails) reject(new Error(JSON.stringify(message.error || message.result.exceptionDetails)));
    else resolve(message.result);
  }
};
function send(method, params = {}) { const id = ++counter; return new Promise((resolve, reject) => { pending.set(id, { resolve, reject }); socket.send(JSON.stringify({ id, method, params })); }); }
async function evaluate(expression) { return (await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true })).result.value; }
async function waitFor(expression) { for (let i = 0; i < 100; i++) { if (await evaluate(expression)) return; await new Promise(resolve => setTimeout(resolve, 300)); } throw new Error('Saved batch did not reach the expected state'); }
try {
  await send('Page.enable');
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check saved batches').click()");
  await waitFor(`!!document.querySelector('[aria-label="Saved batches"]')?.textContent.includes('pme-ui-${fixture}.jpg') && document.querySelector('[aria-label="Saved batches"]').textContent.includes('Edited and checked')`);
  await waitFor("![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Refresh saved drafts').disabled");
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Refresh saved drafts').click()");
  const row = `[...document.querySelectorAll('li')].find(e=>e.textContent.includes('pme-ui-${fixture}.jpg') && e.textContent.includes('Write record · check status'))`;
  await waitFor(`!!(${row})`);
  await evaluate(`([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check write record')).click()`);
  await waitFor(`!!(${row})?.textContent.includes('Edit completed')`);
  await evaluate(`([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Refresh gallery')).click()`);
  await waitFor("document.body.innerText.includes('Gallery scan completed')");
  await waitFor(`!([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Restore original backup')).disabled`);
  await evaluate(`([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Restore original backup')).click()`);
  await waitFor("document.body.innerText.includes('Original photo restored and checked') && document.body.innerText.includes('Gallery scan completed')");
  if (dialogs !== 1) throw new Error('Restore was not explicitly confirmed');
  await waitFor("![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check saved batches').disabled");
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check saved batches').click()");
  await waitFor(`!!document.querySelector('[aria-label="Saved batches"]')?.textContent.includes('pme-ui-${fixture}.jpg') && document.querySelector('[aria-label="Saved batches"]').textContent.includes('Original restored')`);
  console.log('Saved batch reopened after restart and reflected restoration');
} finally { socket.close(); }