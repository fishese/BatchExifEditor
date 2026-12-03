// Run npm run build, then node scripts/photo-assignment-ui-check.js <Chromium executable>.
// Uses an isolated browser profile, synthetic photos, and a mocked Android bridge.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { lstat, mkdtemp, readFile, realpath, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { basename, dirname, join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';

const executable = process.argv[2];
if (!executable) throw new Error('Pass the path to a Chromium executable.');
const build = new URL('../dist/', import.meta.url);
const index = await readFile(new URL('index.html', build), 'utf8');
const js = await readFile(new URL(index.match(/src="(\/assets\/[^"]+\.js)"/)[1].slice(1), build), 'utf8');
const css = await readFile(new URL(index.match(/href="(\/assets\/[^"]+\.css)"/)[1].slice(1), build), 'utf8');

function mockBridge() {
  window.addEventListener('error', event => { window.syntheticPageError = event.message; });
  window.androidBridge = {};
  const photos = ['first', 'second'].map(name => ({
    uri: 'content://pme-synthetic/' + name, name: name + '.jpg', size: 100, modified: 1,
    captureTime: '2024:01:01 09:00:00', metadataStatus: 'needs review', companion: 'not checked',
  }));
  const sessions = ['First dive', 'Second dive'].map((site, index) => ({
    origin: { sourceType: 'manual', recordId: String(index) }, site,
    start: { localWallTime: index === 0 ? '2024-01-01T09:00:00' : '2024-01-01T12:00:00', basis: 'local_unverified' },
    durationSeconds: 3600, gps: null, description: '',
  }));
  if (!localStorage.getItem('pme.sessions.v1')) localStorage.setItem('pme.sessions.v1', JSON.stringify(sessions));
  const responses = {
    choosePhotos: { photos, persisted: true },
    resumePhotos: { photos },
    listDraftReviews: { items: [] },
    batchWriteStatus: { running: false, sourceMutationIdle: true },
    recheck: { results: photos.map((photo, index) => ({ uri: photo.uri, state: index ? 'no metadata change observed' : 'changed' })) },
    thumbnail: { data: '' },
    addListener: { remove() {} },
  };
  window.Capacitor = {
    PluginHeaders: [{ name: 'PhotoBrowser', methods: [
      ...Object.keys(responses), 'readSharedImport', 'readSessionJson', 'writeAvailability', 'removeListener', 'cancelOriginalAccess',
    ].map(name => ({ name, rtype: 'promise' })) }],
    nativePromise: async (plugin, name) => responses[name] ?? {},
  };
}

const profile = await mkdtemp(join(tmpdir(), 'pme-assignment-ui-'));
const fixture = join(profile, 'app.html');
const script = js.replaceAll(/<\/script/gi, '<\\/script');
await writeFile(fixture, `<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><style>${css}</style><div id="root"></div><script>(${mockBridge})();</script><script type="module">${script}</script>`);
const browser = spawn(executable, [
  '--headless=new', '--disable-gpu', '--disable-background-networking', '--disable-extensions', '--disable-sync', '--no-first-run',
  '--remote-debugging-pipe', '--user-data-dir=' + profile, 'about:blank',
], { stdio: ['ignore', 'ignore', 'inherit', 'pipe', 'pipe'], windowsHide: true });
const closed = once(browser, 'close');
const pending = new Map();
let counter = 0, buffer = '';
let sessionId;
browser.stdio[4].setEncoding('utf8').on('data', data => {
  buffer += data;
  const messages = buffer.split('\0');
  buffer = messages.pop();
  for (const raw of messages) {
    const message = JSON.parse(raw);
    const request = pending.get(message.id);
    if (!request) continue;
    pending.delete(message.id);
    if (message.error) request.reject(new Error(message.error.message));
    else request.resolve(message.result);
  }
});
function send(method, params = {}) {
  const id = ++counter;
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    browser.stdio[3].write(JSON.stringify({ id, method, params, sessionId }) + '\0', error => {
      if (error) reject(error);
    });
  });
}
async function evaluate(expression) {
  const result = await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
  if (result.exceptionDetails) throw new Error(result.exceptionDetails.exception?.description || result.exceptionDetails.text);
  return result.result.value;
}
async function waitFor(expression) {
  for (let attempt = 0; attempt < 100; attempt++) {
    if (await evaluate(expression)) return;
    await delay(50);
  }
  const diagnostic = await evaluate(`JSON.stringify({ runtime: window.syntheticPageError, alerts: [...document.querySelectorAll('[role="alert"]')].map(alert => alert.textContent) })`);
  throw new Error('Timed out waiting for: ' + expression + '\n' + diagnostic);
}
const button = text => `[...document.querySelectorAll('button')].find(button => button.textContent.trim() === ${JSON.stringify(text)})`;
const group = name => `[...document.querySelectorAll('.photo-group')].find(group => group.querySelector('summary').textContent.startsWith(${JSON.stringify(name)}))`;
const tile = name => `document.querySelector('[aria-label="View details for ${name}.jpg"]')`;
const handle = name => `${tile(name)}.parentElement.querySelector('.photo-drag-handle')`;
const detail = `document.querySelector('[aria-label="Selected photo details"]')`;
const assignment = `[...${detail}.querySelectorAll('label')].find(label => label.textContent.startsWith('Assignment')).querySelector('select')`;
const review = `[...document.querySelectorAll('section.panel')].find(panel => panel.querySelector('h2')?.textContent === 'Review changes')`;
const position = expression => evaluate(`(() => {
  const box = (${expression}).getBoundingClientRect();
  return { x: Math.round(box.left + box.width / 2), y: Math.round(box.top + box.height / 2) };
})()`);
const touch = (type, point) => send('Input.dispatchTouchEvent', { type, touchPoints: point ? [point] : [] });
const mouse = (type, point, button, buttons) => send('Input.dispatchMouseEvent', { type, ...point, button, buttons, clickCount: 1 });
const summary = name => `(${group(name)}).querySelector('summary')`;
const containsPhoto = (dive, name) => `(${group(dive)}).contains(${tile(name)})`;
const center = name => evaluate(`(() => {
  (${summary(name)}).scrollIntoView({ block: 'center' });
  return new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
})()`);

const timeout = setTimeout(() => browser.kill(), 25_000);
browser.once('close', () => {
  for (const request of pending.values()) request.reject(new Error('Chromium closed during the test'));
  pending.clear();
});
try {
  const { targetInfos } = await send('Target.getTargets');
  ({ sessionId } = await send('Target.attachToTarget', { targetId: targetInfos.find(target => target.type === 'page').targetId, flatten: true }));
  await send('Emulation.setDeviceMetricsOverride', { width: 412, height: 732, deviceScaleFactor: 1, mobile: true });
  await send('Emulation.setTouchEmulationEnabled', { enabled: true });
  await send('Page.navigate', { url: pathToFileURL(fixture).href });
  await waitFor(`!!(${button('Select photos')})`);
  await evaluate(`(${button('Select photos')}).click()`);
  await waitFor(`!!${tile('first')} && ${containsPhoto('First dive', 'first')}`);
  assert.equal(await evaluate(`(${group('Second dive')}).open`), false);
  assert.equal(await evaluate(`getComputedStyle(${handle('first')}).touchAction`), 'none');
  assert.equal(await evaluate(`getComputedStyle(${tile('first')}).touchAction`), 'auto');

  await delay(150);
  await evaluate(`(${button('Create review snapshot')}).click()`);
  await waitFor(`(${review}).textContent.includes('2 photo(s)')`);
  await center('First dive');
  const swipeStart = await position(tile('first'));
  swipeStart.x -= 24;
  const beforeSwipe = await evaluate('window.scrollY');
  await evaluate("document.addEventListener('scrollend', () => { window.syntheticScrollEnded = true; }, { once: true })");
  await touch('touchStart', swipeStart);
  await touch('touchMove', { x: swipeStart.x, y: swipeStart.y - 45 });
  await touch('touchMove', { x: swipeStart.x, y: swipeStart.y - 100 });
  await touch('touchEnd');
  await waitFor(`window.syntheticScrollEnded && window.scrollY > ${beforeSwipe + 20}`);
  assert.equal(await evaluate(`!!${detail}`), false);
  await center('First dive');
  let start = await position(handle('first'));
  let target = await position(summary('Second dive'));
  await touch('touchStart', start);
  await touch('touchMove', target);
  await waitFor(`(${group('Second dive')}).hasAttribute('data-drop-active')`);
  await touch('touchCancel');
  await waitFor(`!document.querySelector('[data-drop-active]')`);
  assert.equal(await evaluate(containsPhoto('First dive', 'first')), true);
  assert.equal(await evaluate(`(${review}).textContent.includes('2 photo(s)')`), true);

  // Holding a captured touch at the viewport edge moves the document.
  await touch('touchStart', start);
  const beforeScroll = await evaluate('window.scrollY');
  await touch('touchMove', { x: start.x, y: 710 });
  await waitFor(`window.scrollY > ${beforeScroll + 20}`);
  target = await position(summary('Second dive'));
  await touch('touchMove', target);
  await waitFor(`(${group('Second dive')}).hasAttribute('data-drop-active')`);
  await touch('touchEnd');
  await waitFor(`${containsPhoto('Second dive', 'first')} && !(${review}).textContent.includes('2 photo(s)')`);
  assert.equal(await evaluate(`!!${detail}`), false);
  assert.equal(await evaluate(containsPhoto('First dive', 'second')), true);

  await send('Emulation.setTouchEmulationEnabled', { enabled: false });
  await send('Emulation.setDeviceMetricsOverride', { width: 412, height: 732, deviceScaleFactor: 1, mobile: false });
  await center('Second dive');
  start = await position(handle('first'));
  target = await position(summary('Unassigned'));
  await mouse('mousePressed', start, 'left', 1);
  await mouse('mouseMoved', target, 'none', 1);
  await waitFor(`(${group('Unassigned')}).hasAttribute('data-drop-active')`);
  await mouse('mouseReleased', target, 'left', 0);
  await waitFor(`${containsPhoto('Unassigned', 'first')}`);
  assert.equal(await evaluate(`JSON.parse(localStorage.getItem('pme.batch.v1')).moves['content://pme-synthetic/first']`), '');

  await evaluate(`${tile('first')}.click()`);
  await waitFor(`!!${detail}`);
  assert.equal(await evaluate(`(${assignment}).value`), '');
  await evaluate(`(() => {
    const select = ${assignment};
    Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set.call(select, (${group('Second dive')}).dataset.photoGroup);
    select.dispatchEvent(new Event('change', { bubbles: true }));
  })()`);
  await waitFor(containsPhoto('Second dive', 'first'));
  await evaluate(`(${button('Reset to suggestion')}).click()`);
  await waitFor(`${containsPhoto('First dive', 'first')}`);
  await delay(150);
  await evaluate(`(${button('Create review snapshot')}).click()`);
  await waitFor(`!!(${button('Recheck sources')})`);
  await evaluate(`(${button('Recheck sources')}).click()`);
  await waitFor(`(${assignment}).disabled && !${handle('first')}`);
  assert.equal(await evaluate(`!!${handle('second')}`), true);
  assert.equal(await evaluate(`(${button('Create review snapshot')}).disabled`), true);
  console.log('Thumbnail scrolling, touch and mouse drops, edge scrolling, cancellation, review invalidation, Unassigned, manual selection, reset, and source locks passed.');
} finally {
  clearTimeout(timeout);
  browser.kill();
  await closed;
  const [tempRoot, actualProfile, profileStat] = await Promise.all([realpath(tmpdir()), realpath(profile), lstat(profile)]);
  if (profileStat.isSymbolicLink() || dirname(actualProfile).toLowerCase() !== tempRoot.toLowerCase() ||
      !basename(actualProfile).startsWith('pme-assignment-ui-')) throw new Error('Refusing to remove an unexpected browser profile');
  await rm(actualProfile, { recursive: true, force: true, maxRetries: 5 });
}
