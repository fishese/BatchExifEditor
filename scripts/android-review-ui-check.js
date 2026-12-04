// Emulator WebView inspection. Does not interact with shared files.
const targets = await (await fetch('http://127.0.0.1:9225/json')).json();
const page = targets.find(target => target.url === 'https://localhost/');
if (!page) throw new Error('App WebView unavailable');
const socket = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let id = 0;
function evaluate(expression) {
  return new Promise((resolve, reject) => {
    const request = ++id;
    const listener = event => {
      const message = JSON.parse(event.data);
      if (message.id !== request) return;
      socket.removeEventListener('message', listener);
      if (message.error || message.result?.exceptionDetails) reject(new Error(JSON.stringify(message.error || message.result.exceptionDetails)));
      else resolve(message.result.result.value);
    };
    socket.addEventListener('message', listener);
    socket.send(JSON.stringify({ id: request, method: 'Runtime.evaluate', params: { expression, returnByValue: true, awaitPromise: true } }));
  });
}
try {
  if (process.env.PME_UI_RESUME === '1') {
    await evaluate("document.querySelectorAll('button').forEach(b => { if (b.textContent.trim() === 'Resume last folder') b.click(); })");
    for (let i = 0; i < 60; i++) {
      if ((await evaluate('document.body.innerText')).includes('Group photos')) break;
      await new Promise(resolve => setTimeout(resolve, 500));
    }
  }
  if (process.env.PME_UI_SELECT === '1') {
    await evaluate("[...document.querySelectorAll('button')].find(b => b.textContent.includes('pme-ui-'))?.click()");
  }
  if (process.env.PME_UI_CONFIG === '1') {
    await evaluate("(() => { const s=document.querySelector('.photo-detail select'); if(!s) throw Error('Select the test photo'); s.value=s.options[1].value; s.dispatchEvent(new Event('change',{bubbles:true})); })()");
    await new Promise(resolve => setTimeout(resolve, 250));
    await evaluate("(() => { const z=[...document.querySelectorAll('label')].find(x=>x.textContent.includes('Batch site IANA timezone')).querySelector('input'); Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(z,'Asia/Singapore'); z.dispatchEvent(new Event('input',{bubbles:true})); })()");
    await new Promise(resolve => setTimeout(resolve, 250));
    await evaluate("(() => { for (const text of ['I have checked the imported local session times','I confirm this timezone applies to the selected photos']) { const e=[...document.querySelectorAll('label')].find(x=>x.textContent.includes(text)).querySelector('input'); if(!e.checked) e.click(); } })()");
    await new Promise(resolve => setTimeout(resolve, 250));
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Resolve photo offsets')?.click()");
    for (let i = 0; i < 60; i++) {
      const done = await evaluate("[...document.querySelectorAll('button')].some(b=>b.textContent.trim()==='Resolve photo offsets' && !b.disabled)");
      if (done) break;
      await new Promise(resolve => setTimeout(resolve, 500));
    }
  }
  if (process.env.PME_UI_REVIEW === '1') {
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Preview changes & continue')?.click()");
    await new Promise(resolve => setTimeout(resolve, 250));
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check original photo access')?.click()");
    for (let i = 0; i < 60; i++) {
      if ((await evaluate('document.body.innerText')).includes('Original bytes read and fingerprinted')) break;
      await new Promise(resolve => setTimeout(resolve, 500));
    }
  }
  if (process.env.PME_UI_PREPARE === '1') {
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Prepare drafts for assigned photos')?.click()");
    for (let i = 0; i < 90; i++) {
      const text = await evaluate('document.body.innerText');
      if (text.includes('Draft preparation finished') || text.includes('Draft preparation stopped')) break;
      await new Promise(resolve => setTimeout(resolve, 500));
    }
  }
  if (process.env.PME_UI_MANAGE === '1') {
    const { readFile, writeFile } = await import('node:fs/promises');
    const fixture = (await readFile('.tools/ui-fixture-id.txt', 'utf8')).trim();
    if (!/^[a-f0-9]{32}$/.test(fixture)) throw new Error('Invalid synthetic fixture ID');
    const name = `pme-ui-${fixture}.jpg`;
    const quoted = JSON.stringify(name);
    const sha = await evaluate(`[...document.querySelectorAll('li')].find(e=>e.textContent.includes(${quoted})&&e.querySelector('code.hash-value'))?.querySelector('code.hash-value')?.textContent`);
    if (!/^[a-f0-9]{64}$/.test(sha || '')) throw new Error('Synthetic photo fingerprint unavailable');
    await writeFile('.tools/ui-original-hash.txt', sha);
    const check = await evaluate(`(() => { const row=[...document.querySelectorAll('li')].find(e=>e.textContent.includes(${quoted})&&[...e.querySelectorAll('button')].some(b=>b.textContent.trim()==='Check again')); if(!row) return false; [...row.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check again').click(); return true; })()`);
    if (!check) throw new Error('Saved synthetic draft unavailable');
    let checked = false;
    for (let i = 0; i < 60; i++) {
      checked = await evaluate(`[...document.querySelectorAll('li')].some(e=>e.textContent.includes(${quoted})&&e.textContent.includes('Original and private copies checked'))`);
      if (checked) break;
      await new Promise(resolve => setTimeout(resolve, 500));
    }
    if (!checked) throw new Error('Saved draft recheck failed');
    await evaluate(`(() => { const row=[...document.querySelectorAll('li')].find(e=>e.textContent.includes(${quoted})&&[...e.querySelectorAll('button')].some(b=>b.textContent.trim()==='Remove private copies')); [...row.querySelectorAll('button')].find(b=>b.textContent.trim()==='Remove private copies').click(); })()`);
    let removed = false;
    for (let i = 0; i < 60; i++) {
      removed = await evaluate(`![...document.querySelectorAll('li')].some(e=>e.textContent.includes(${quoted})&&[...e.querySelectorAll('button')].some(b=>b.textContent.trim()==='Remove private copies'))`);
      if (removed) break;
      await new Promise(resolve => setTimeout(resolve, 500));
    }
    if (!removed) throw new Error('Synthetic private draft was not removed');
    console.log('Saved draft rechecked and private copies removed');
  }
  const screen = await evaluate('document.body.innerText');
  if (!screen.includes('Private draft previews') || !screen.includes('Prepare drafts for assigned photos') || !screen.includes('Refresh saved drafts'))
    throw new Error('Draft controls missing from the rendered Android app');
  if (process.env.PME_UI_SHOW === '1') console.log(screen);
  if (process.env.PME_UI_DETAILS === '1') console.log(await evaluate("localStorage.getItem('pme.batch.v1')"));
  if (process.env.PME_UI_DOM === '1') console.log(await evaluate("JSON.stringify([...document.querySelectorAll('input,select')].map(e=>({type:e.type,placeholder:e.placeholder,value:e.value,outer:e.outerHTML.slice(0,220)})))"));
  if (process.env.PME_UI_DOM === '1') console.log(await evaluate("JSON.stringify([...document.querySelectorAll('label')].filter(e=>e.querySelector('input[type=checkbox]')).map(e=>({text:e.textContent,checked:e.querySelector('input').checked,disabled:e.querySelector('input').disabled})))"));
  console.log('Draft review controls rendered in the Android WebView');
} finally { socket.close(); }
