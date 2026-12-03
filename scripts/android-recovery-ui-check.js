// Exercises a uniquely named synthetic emulator fixture created by DraftUiFixtureInstrumentedTest.
const id = process.env.PME_UI_RECOVERY_ID;
if (!/^[a-f0-9]{32}$/.test(id || '')) throw new Error('Select a synthetic fixture');
const prefix = process.env.PME_UI_RECOVERY_PREFIX || 'pme-ui';
if (!['pme-ui', 'pme-phone-process'].includes(prefix)) throw new Error('Invalid synthetic fixture prefix');
const port = process.env.PME_UI_CDP_PORT || '9225';
if (!/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65535) throw new Error('Select a valid test WebView port');
const targets = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
const page = targets.find(target => target.url === 'https://localhost/');
if (!page) throw new Error('App WebView unavailable');
const debuggerPath = new URL(page.webSocketDebuggerUrl).pathname;
if (!/^\/devtools\/page\/[a-zA-Z0-9_-]+$/.test(debuggerPath)) throw new Error('Unexpected WebView debugger path');
const socket = new WebSocket(`ws://127.0.0.1:${port}${debuggerPath}`);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let next = 0, dialogCount = 0;
const pending = new Map();
socket.onmessage = event => {
  const message = JSON.parse(event.data);
  if (message.method === 'Page.javascriptDialogOpening') {
    if (!message.params.message.includes('Restore the saved original') && !message.params.message.includes('Remove the saved backup and working copies')) throw new Error('Unexpected confirmation');
    dialogCount++;
    send('Page.handleJavaScriptDialog', { accept: true }).catch(() => {});
  }
  if (message.id && pending.has(message.id)) {
    const { resolve, reject } = pending.get(message.id); pending.delete(message.id);
    if (message.error || message.result?.exceptionDetails) reject(new Error(JSON.stringify(message.error || message.result.exceptionDetails)));
    else resolve(message.result);
  }
};
function send(method, params = {}) {
  const id = ++next;
  return new Promise((resolve, reject) => { pending.set(id, { resolve, reject }); socket.send(JSON.stringify({ id, method, params })); });
}
async function evaluate(expression) { return (await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true })).result.value; }
async function waitFor(expression) {
  for (let i = 0; i < 60; i++) {
    if (await evaluate(expression)) return;
    await new Promise(resolve => setTimeout(resolve, 500));
  }
  throw new Error('Recovery screen did not reach the expected state');
}
try {
  await send('Page.enable');
  const row = `[...document.querySelectorAll('li')].find(e=>e.textContent.includes('${prefix}-${id}.jpg'))`;
  await waitFor(`!!(${row})?.textContent.includes('Write record · check status')`);
  const check = `[...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check write record')`;
  await waitFor(`(${check})?.disabled === false`);
  // Simulate a fast second click while the explicit refresh is being dispatched.
  await evaluate(`([...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Refresh saved drafts')).click(); (${check}).click()`);
  await new Promise(resolve => setTimeout(resolve, 100));
  await waitFor(`(${check})?.disabled === false`);
  await evaluate(`(${check}).click()`);
  await waitFor(`!!(${row})?.textContent.includes('Edit completed')`);
  await evaluate(`([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Restore original backup')).click()`);
  await waitFor("document.body.innerText.includes('Original photo restored and checked')");
  if (dialogCount !== 1) throw new Error('Recovery confirmation was not shown');
  if (process.env.PME_UI_TEST_CLEANUP === '1') {
    await evaluate(`([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check write record')).click()`);
    await waitFor(`!!(${row})?.textContent.includes('Original restored')`);
    await evaluate(`([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Remove private backup')).click()`);
    await waitFor("document.body.innerText.includes('Private backup and working copies removed')");
    if (dialogCount !== 2) throw new Error('Backup cleanup confirmation was not shown');
    await evaluate(`([...(${row}).querySelectorAll('button')].find(b=>b.textContent.trim()==='Check write record')).click()`);
    await waitFor(`!!(${row})?.textContent.includes('Backup removed; record retained')`);
  }
  console.log('Recovery screen inspected and restored the synthetic photo' + (process.env.PME_UI_TEST_CLEANUP === '1' ? '; confirmed backup cleanup' : ''));

} finally { socket.close(); }
