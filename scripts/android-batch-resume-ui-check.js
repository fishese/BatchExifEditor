// Reopens and resumes a partially completed batch of two synthetic photos.
const first = process.env.PME_UI_DRAFT_ID, second = process.env.PME_UI_SECOND_ID;
if (!/^[a-f0-9]{32}$/.test(first || '') || !/^[a-f0-9]{32}$/.test(second || '') || first === second) throw new Error('Select two synthetic fixtures');
const prefix = process.env.PME_UI_DRAFT_PREFIX || 'pme-ui';
if (!['pme-ui', 'pme-phone-process'].includes(prefix)) throw new Error('Invalid synthetic fixture prefix');
const targets = await (await fetch('http://127.0.0.1:9225/json')).json();
const page = targets.find(target => target.url === 'https://localhost/'); if (!page) throw new Error('App WebView unavailable');
const socket = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let counter = 0, dialogs = 0; const pending = new Map();
socket.onmessage = event => {
  const message = JSON.parse(event.data);
  if (message.method === 'Page.javascriptDialogOpening') {
    if (!message.params.message.includes('Apply the reviewed edits') || !message.params.message.includes('1 photo(s) were already completed')) throw new Error('Unexpected resume confirmation');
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
  const batch = `[...document.querySelectorAll('[aria-label="Saved batches"] details')].find(e=>e.textContent.includes('${prefix}-${first}.jpg') && e.textContent.includes('${prefix}-${second}.jpg'))`;
  await waitFor(`!!(${batch}) && !!([...(${batch}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Review remaining edits'))`);
  await evaluate(`(${batch}).querySelector('summary').click()`);
  if (!(await evaluate(`(${batch}).textContent.includes('The last attempt was stopped.')`))) throw new Error('Stopped attempt not shown after restart');
  await evaluate(`([...(${batch}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Review remaining edits')).click()`);
  const reviewed = `document.querySelector('[aria-label="Reviewed batch"]')`;
  await waitFor(`!!(${reviewed})?.textContent.includes('${prefix}-${first}.jpg') && (${reviewed}).textContent.includes('${prefix}-${second}.jpg')`);
  const firstReview = `[...(${reviewed}).querySelectorAll('li')].find(e=>e.textContent.includes('${prefix}-${first}.jpg'))`;
  const secondReview = `[...(${reviewed}).querySelectorAll('li')].find(e=>e.textContent.includes('${prefix}-${second}.jpg'))`;
  if (!(await evaluate(`(${firstReview}).textContent.includes('Already edited and checked') && (${secondReview}).textContent.includes('Prepared change')`))) throw new Error('Resume review did not distinguish completed and pending photos');
  await waitFor("![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Apply reviewed edits').disabled");
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Apply reviewed edits').click()");
  const results = `document.querySelector('[aria-label="Batch results"]')`;
  await waitFor(`!!(${results}) && [...(${results}).querySelectorAll('li')].some(e=>e.textContent.includes('${prefix}-${first}.jpg') && e.textContent.includes('Previously edited and checked')) && [...(${results}).querySelectorAll('li')].some(e=>e.textContent.includes('${prefix}-${second}.jpg') && e.textContent.includes('Edited and checked'))`);
  if (dialogs !== 1) throw new Error('Resume was not explicitly confirmed');
  console.log('Rechecked saved batch, distinguished completed photo, and applied remaining edit');
} finally { socket.close(); }