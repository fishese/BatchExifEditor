// Checks a possible prior-edit match using two uniquely named synthetic emulator photos.
const candidate = process.env.PME_UI_CANDIDATE_ID, edited = process.env.PME_UI_DRAFT_ID;
if (!/^[a-f0-9]{32}$/.test(candidate || '') || !/^[a-f0-9]{32}$/.test(edited || '')) throw new Error('Select synthetic fixtures');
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
    socket.send(JSON.stringify({ id, method: 'Runtime.evaluate', params: { expression, returnByValue: true, awaitPromise: true } }));
  });
}
async function waitFor(expression) {
  for (let i = 0; i < 100; i++) {
    if (await evaluate(expression)) return;
    await new Promise(resolve => setTimeout(resolve, 300));
  }
  throw new Error('History lookup did not reach the expected state');
}
try {
  if (process.env.PME_UI_SEED === '1') {
    const uri = process.env.PME_UI_PHOTO_URI;
    if (!/^content:\/\/media\/external\/images\/media\/\d+$/.test(uri || '')) throw new Error('Invalid synthetic photo address');
    const batch = { photoUris: [uri], sources: [], moves: {}, needsRescan: [], gpsMode: 'keep' };
    await evaluate(`(() => { localStorage.setItem('pme.batch.v1', ${JSON.stringify(JSON.stringify(batch))}); location.reload(); return true; })()`);
    console.log('Saved synthetic selection prepared');
  } else {
    await waitFor("!![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Resume saved photos')");
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Resume saved photos').click()");
    const photo = `pme-ui-${candidate}.jpg`;
    await waitFor(`[...document.querySelectorAll('button')].some(b=>b.getAttribute('aria-label') === ${JSON.stringify(`View details for pme-ui-${candidate}.jpg`)})`);
    await waitFor("!![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check local edit history')");
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check local edit history').click()");
    await waitFor("document.body.innerText.includes('Local history check finished')");
    await evaluate(`[...document.querySelectorAll('button')].find(b=>b.getAttribute('aria-label') === ${JSON.stringify(`View details for pme-ui-${candidate}.jpg`)}).click()`);
    await waitFor("document.querySelector('.photo-detail')?.textContent.includes('Possible prior edit · review required')");
    const detail = await evaluate("document.querySelector('.photo-detail').textContent");
    if (!detail.includes(`Possible baseline: pme-ui-${edited}.jpg`) || !detail.includes('2025:04:13 09:00:00')) throw new Error('Expected review-only baseline hint missing');
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Forget saved photos').click()");
    await waitFor("document.body.innerText.includes('Saved photo selection forgotten')");
    console.log('Matching image was flagged for review with the saved original-time hint');
  }
} finally { socket.close(); }