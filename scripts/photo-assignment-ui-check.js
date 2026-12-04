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
  window.syntheticDrafts = [];
  window.syntheticResolutions = [];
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
    chooseFolder: {
      photos: photos.map((p, idx) => idx === 0
        ? { ...p, companion: 'ORF candidate', companionName: 'first.orf', companionUri: 'content://pme-synthetic/first-orf' }
        : { ...p, companion: 'none found' }),
      orphanRaws: [],
      occupiedNames: ['first.jpg', 'first.orf', 'second.jpg'],
      folder: 'primary:testexif',
      folderUri: 'content://pme-synthetic/tree/testexif',
      persisted: true,
    },
    resumePhotos: { photos },
    forgetPhotos: {},
    listDraftReviews: { items: [] },
    batchWriteStatus: { running: false, sourceMutationIdle: true },
    recheck: { results: photos.map((photo, index) => ({ uri: photo.uri, state: index ? 'no metadata change observed' : 'changed' })) },
    thumbnail: { data: '' },
    requestOriginalAccess: {},
    checkOriginalAccess: {},
    resolveWallTime: {},
    prepareDraftReview: {},
    addListener: { remove() {} },
  };
  window.Capacitor = {
    PluginHeaders: [{ name: 'PhotoBrowser', methods: [
      ...Object.keys(responses), 'readSharedImport', 'readSessionJson', 'writeAvailability', 'removeListener', 'cancelOriginalAccess', 'reopenDraftReview', 'prepareBatchReview',
    ].map(name => ({ name, rtype: 'promise' })) }],
    nativePromise: async (plugin, name, options) => {
      if (name === 'listDraftReviews' && window.syntheticSavedDrafts) return { items: window.syntheticSavedDrafts };
      if (name === 'reopenDraftReview') return { reviewId: options.reviewId, name: options.uri.split('/').pop() + '.jpg', status: 'MATCHES_DRAFT', original: '2024:01:01 09:00:00', corrected: '2024:01:01 08:59:00', zone: 'UTC', offset: '+00:00', stagedSize: 2048, gpsAction: 'keep', warnings: [] };
      if (name === 'checkOriginalAccess') return { results: options.sources.map(source => ({ uri: source.uri, state: 'original bytes fingerprinted', sha256: 'a'.repeat(64) })) };
      if (name === 'resolveWallTime') {
        window.syntheticResolutions.push(options.wallTime);
        if (window.holdResolution) await new Promise(resolve => { window.finishResolution = resolve; });
        return { status: 'unique', candidates: [{ epochMillis: Date.parse(options.wallTime + 'Z'), offsetMinutes: 0 }] };
      }
      if (name === 'prepareDraftReview') {
        window.syntheticDrafts.push(options);
        const reviewId = String(window.syntheticDrafts.length).padStart(32, '0');
        return { reviewId, name: options.name, status: 'NO_CHANGE', original: options.original, corrected: options.expectedCorrected, zone: options.zone, offset: '+00:00', stagedSize: 2048, gpsAction: options.gpsAction, warnings: [] };
      }
      if (name === 'prepareBatchReview') {
        return {
          batchId: 'b'.repeat(32),
          reviewToken: 't'.repeat(64),
          items: options.reviewIds.map((reviewId, i) => ({ reviewId, name: i === 0 ? 'first.jpg' : 'second.jpg', uri: 'content://pme-synthetic/' + (i === 0 ? 'first' : 'second'), status: 'MATCHES_DRAFT', original: '2024:01:01 09:00:00', corrected: '2024:01:01 09:00:00', zone: 'UTC', offset: '+00:00', stagedSize: 2048, gpsAction: 'keep', warnings: [] })),
        };
      }
      return responses[name] ?? {};
    },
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
  const diagnostic = await evaluate(`JSON.stringify({ runtime: window.syntheticPageError, alerts: [...document.querySelectorAll('[role="alert"]')].map(alert => alert.textContent), statuses: [...document.querySelectorAll('[role="status"]')].map(el => el.textContent), drafts: window.syntheticDrafts.length, prepBtn: [...document.querySelectorAll('button')].filter(b=>b.textContent.includes('Prepare')).map(b=>[b.textContent.trim(), b.disabled]) })`);
  throw new Error('Timed out waiting for: ' + expression + '\n' + diagnostic);
}
const button = text => `[...document.querySelectorAll('button')].find(button => button.textContent.trim() === ${JSON.stringify(text)})`;
const undo = button('Undo assignment');
const redo = button('Redo assignment');
const historyEmpty = `(${undo}).disabled && (${redo}).disabled`;
const group = name => `[...document.querySelectorAll('.photo-group')].find(group => group.querySelector('summary').textContent.startsWith(${JSON.stringify(name)}))`;
const tile = name => `document.querySelector('[aria-label="View details for ${name}.jpg"]')`;
const handle = name => `${tile(name)}.parentElement.querySelector('.photo-drag-handle')`;
const detail = `document.querySelector('[aria-label="Selected photo details"]')`;
const assignment = `[...${detail}.querySelectorAll('label')].find(label => label.textContent.startsWith('Assignment')).querySelector('select')`;
const review = `[...document.querySelectorAll('section.panel')].find(panel => panel.querySelector('h2')?.textContent === 'Review changes')`;
const input = text => `[...document.querySelectorAll('label')].find(label => label.textContent.trim().startsWith(${JSON.stringify(text)}))?.querySelector('input')`;
const override = index => `document.querySelectorAll('.session-clock input')[${index}]`;
const batchZoneConfirmation = input('I confirm this timezone applies to the selected photos');
const secondSessionZone = `document.querySelectorAll('.session-zone')[1]`;
const updateInput = (element, value) => evaluate(`(() => {
  const input = ${element};
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, ${JSON.stringify(value)});
  input.dispatchEvent(new Event('input', { bubbles: true }));
})()`);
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
  assert.equal(await evaluate(historyEmpty), true);
  assert.equal(await evaluate(`(${group('Second dive')}).open`), false);
  assert.equal(await evaluate(`getComputedStyle(${handle('first')}).touchAction`), 'none');
  assert.equal(await evaluate(`getComputedStyle(${tile('first')}).touchAction`), 'auto');

  await delay(150);
  await evaluate(`(${button('Preview changes & continue')}).click()`);
  await waitFor(`!!(${button('Recheck sources')})`);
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
  assert.equal(await evaluate(historyEmpty), true);

  // Holding a captured touch at the viewport edge moves the document.
  await touch('touchStart', start);
  const beforeScroll = await evaluate('window.scrollY');
  await touch('touchMove', { x: start.x, y: 710 });
  await waitFor(`window.scrollY > ${beforeScroll + 20}`);
  target = await position(summary('Second dive'));
  await touch('touchMove', target);
  await waitFor(`(${group('Second dive')}).hasAttribute('data-drop-active')`);
  await touch('touchEnd');
  await waitFor(`${containsPhoto('Second dive', 'first')} && !(${button('Recheck sources')})`);
  assert.equal(await evaluate(`!!${detail}`), false);
  assert.equal(await evaluate(containsPhoto('First dive', 'second')), true);
  await evaluate(`(${undo}).click()`);
  await waitFor(containsPhoto('First dive', 'first'));
  await evaluate(`(${redo}).click()`);
  await waitFor(containsPhoto('Second dive', 'first'));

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
  assert.equal(await evaluate(`${detail}.textContent.includes('Grouping time estimate') && ${detail}.textContent.includes('2024-01-01T09:00:00')`), true);
  await evaluate(`(() => {
    const select = ${assignment};
    Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set.call(select, (${group('Second dive')}).dataset.photoGroup);
    select.dispatchEvent(new Event('change', { bubbles: true }));
  })()`);
  await waitFor(containsPhoto('Second dive', 'first'));
  await evaluate(`(${button('Reset to suggestion')}).click()`);
  await waitFor(`${containsPhoto('First dive', 'first')}`);
  await evaluate(`(${undo}).click()`);
  await waitFor(containsPhoto('Second dive', 'first'));
  await evaluate(`(${redo}).click()`);
  await waitFor(`${containsPhoto('First dive', 'first')} && !Object.hasOwn(JSON.parse(localStorage.getItem('pme.batch.v1')).moves, 'content://pme-synthetic/first')`);
  await delay(150);
  await evaluate(`(${button('Preview changes & continue')}).click()`);
  await waitFor(`!!(${button('Recheck sources')})`);
  assert.equal(await evaluate(`(${button('Prepare & Review 2 photo(s)')}).classList.contains('primary')`), true);
  assert.equal(await evaluate(`document.querySelector('.review-details')?.open`), false);
  assert.equal(await evaluate(`document.querySelector('.advanced-options')?.open`), false);
  assert.equal(await evaluate(`(${review}).textContent.includes('three copies')`), true);
  await evaluate(`(${button('Recheck sources')}).click()`);
  await waitFor(`(${assignment}).disabled && !${handle('first')}`);
  assert.equal(await evaluate(`!!${handle('second')}`), true);
  assert.equal(await evaluate(`(${button('Preview changes & continue')}).disabled`), true);
  assert.equal(await evaluate(historyEmpty), true);
  await evaluate(`(${button('Rescan selected photos')}).click()`);
  await waitFor(`${containsPhoto('Unassigned', 'first')} && !(${button('Preview changes & continue')}).disabled`);
  assert.equal(await evaluate(historyEmpty), true);
  console.log('Thumbnail scrolling, touch and mouse drops, edge scrolling, cancellation, review invalidation, Unassigned, manual selection, reset, and source locks passed.');

  await evaluate(`(${button('Forget saved photos')}).click()`);
  await waitFor(`!(${button('Forget saved photos')})`);
  await evaluate(`(${button('Select photos')}).click()`);
  await waitFor(`!(${button('Preview changes & continue')}).disabled && ${containsPhoto('First dive', 'second')}`);
  await evaluate(`${tile('first')}.click()`);
  await waitFor(`!!${detail}`);
  await evaluate(`document.querySelector('.session-clock').open = true`);
  await updateInput(override(0), '36000');
  await waitFor(`${detail}.textContent.includes('2023-12-31T23:00:00')`);
  assert.equal(await evaluate(containsPhoto('First dive', 'first')), true);
  await evaluate(`(${button('Preview changes & continue')}).click()`);
  await waitFor(`(${review}).textContent.includes('Session camera clock error: 36000 s (batch: 0 s)')`);

  await updateInput(input('Batch site IANA timezone'), 'UTC');
  await waitFor(`localStorage.getItem('pme.preferredZone') === 'UTC' && !(${batchZoneConfirmation}).disabled`);
  await evaluate(`(${secondSessionZone}).open = true`);
  await updateInput(`(${secondSessionZone}).querySelector('input[type=text]')`, 'UTC');
  await waitFor(`!(${secondSessionZone}).querySelector('input[type=checkbox]').disabled`);
  await evaluate(`(${secondSessionZone}).querySelector('input[type=checkbox]').click()`);
  await waitFor(`(${secondSessionZone}).querySelector('input[type=checkbox]').checked`);
  await evaluate(`(${batchZoneConfirmation}).click()`);
  await waitFor(`!(${button('Resolve photo offsets')}).disabled`);
  await evaluate(`window.holdResolution = true; (${button('Resolve photo offsets')}).click()`);
  await waitFor('!!window.finishResolution');
  await evaluate(`(${button('Preview changes & continue')}).click()`);
  await waitFor(`!!(${button('Recheck sources')})`);
  await updateInput(override(0), '60');
  await evaluate('window.holdResolution = false; window.finishResolution();');
  await waitFor(`${detail}.textContent.includes('2024-01-01T08:59:00')`);
  assert.equal(await evaluate(`(${batchZoneConfirmation}).checked`), false);
  assert.equal(await evaluate(`(${secondSessionZone}).querySelector('input[type=checkbox]').checked`), false);
  assert.equal(await evaluate(`!!(${button('Recheck sources')}) || ${detail}.textContent.includes('Site offset')`), false);

  await updateInput(`(${secondSessionZone}).querySelector('input[type=text]')`, '');
  await updateInput(override(1), '-30');
  await evaluate(`(() => {
    const select = ${assignment};
    Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set.call(select, (${group('Second dive')}).dataset.photoGroup);
    select.dispatchEvent(new Event('change', { bubbles: true }));
  })()`);
  await waitFor(`${containsPhoto('Second dive', 'first')} && ${detail}.textContent.includes('2024-01-01T09:00:30')`);
  await evaluate(`(${undo}).click()`);
  await waitFor(`${containsPhoto('First dive', 'first')} && ${detail}.textContent.includes('2024-01-01T08:59:00')`);
  await evaluate(`(${batchZoneConfirmation}).click()`);
  await waitFor(`!(${button('Resolve photo offsets')}).disabled`);
  await evaluate(`(${button('Resolve photo offsets')}).click()`);
  await waitFor(`${detail}.textContent.includes('Site offset (UTC)')`);
  await evaluate(`(${button('Preview changes & continue')}).click()`);
  await waitFor(`!!(${button('Recheck sources')})`);
  await evaluate(`(${redo}).click()`);
  await waitFor(`${containsPhoto('Second dive', 'first')} && ${detail}.textContent.includes('2024-01-01T09:00:30')`);
  assert.equal(await evaluate(`(${batchZoneConfirmation}).checked || !!(${button('Recheck sources')}) || ${detail}.textContent.includes('Site offset')`), false);
  await evaluate(`(${batchZoneConfirmation}).click()`);
  await waitFor(`!(${button('Resolve photo offsets')}).disabled`);
  await evaluate(`(${button('Resolve photo offsets')}).click()`);
  await waitFor(`${detail}.textContent.includes('Site offset (UTC)')`);
  assert.deepEqual(await evaluate('window.syntheticResolutions.slice(-2)'), ['2024-01-01T09:00:30', '2024-01-01T08:59:00']);
  await evaluate(`(${button('Preview changes & continue')}).click()`);
  await waitFor(`!!(${button('Check original photo access')})`);
  await evaluate(`(${button('Check original photo access')}).click()`);
  await waitFor(`document.body.textContent.includes('Original bytes read and fingerprinted')`);
  await evaluate(`(${button('Prepare drafts for assigned photos')}).click()`);
  await waitFor('window.syntheticDrafts.length === 2');
  assert.deepEqual(await evaluate('window.syntheticDrafts.map(draft => [draft.cameraErrorSeconds, draft.expectedCorrected])'), [[-30, '2024:01:01 09:00:30'], [60, '2024:01:01 08:59:00']]);

  await send('Page.reload');
  await waitFor(`!!(${button('Resume saved photos')})`);
  await evaluate(`(${button('Resume saved photos')}).click()`);
  await waitFor(`${containsPhoto('Second dive', 'first')} && (${override(0)}).value === '60' && (${override(1)}).value === '-30'`);
  assert.equal(await evaluate(historyEmpty), true);
  assert.equal(await evaluate(`(${batchZoneConfirmation}).checked`), false);
  await updateInput(override(1), '1.5');
  await waitFor(`(${override(1)}).getAttribute('aria-invalid') === 'true'`);
  await evaluate(`(${batchZoneConfirmation}).click()`);
  await waitFor(`!(${button('Resolve photo offsets')}).disabled`);
  await evaluate(`(${button('Resolve photo offsets')}).click()`);
  await waitFor(`window.syntheticResolutions.length === 1 && !(${button('Resolve photo offsets')})?.disabled`);
  assert.deepEqual(await evaluate('window.syntheticResolutions'), ['2024-01-01T08:59:00']);
  await evaluate(`(${button('Preview changes & continue')}).click()`);
  await waitFor(`(${review}).textContent.includes('Check the batch and session camera clock errors')`);
  await evaluate(`(${button('Check original photo access')}).click()`);
  await waitFor(`document.body.textContent.includes('Original bytes read and fingerprinted')`);
  await evaluate(`(${button('Prepare drafts for assigned photos')}).click()`);
  await waitFor(`document.body.textContent.includes('Draft preparation finished.')`);
  assert.deepEqual(await evaluate('window.syntheticDrafts.map(draft => draft.name)'), ['second.jpg']);
  await evaluate(`${tile('second')}.click()`);
  await waitFor(`!!${detail} && ${detail}.textContent.includes('second.jpg')`);
  await evaluate(`(() => {
    const select = ${assignment};
    Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set.call(select, '');
    select.dispatchEvent(new Event('change', { bubbles: true }));
  })()`);
  await waitFor(`${containsPhoto('Unassigned', 'second')} && !(${undo}).disabled`);
  await evaluate(`(${undo}).click()`);
  await waitFor(`${containsPhoto('First dive', 'second')} && !(${redo}).disabled`);
  await evaluate(`(() => {
    const buttons = document.querySelectorAll('.sessions li:nth-child(2) button');
    buttons[buttons.length - 2].click();
  })()`);
  await waitFor(`!!document.querySelector('#session-editor')`);
  await evaluate(`window.confirm = () => true; document.querySelector('.sessions li:nth-child(2) button:last-child').click()`);
  await waitFor(`${containsPhoto('Unassigned', 'first')} && !(${override(1)}) && !document.querySelector('#session-editor')`);
  assert.equal(await evaluate(historyEmpty), true);
  assert.deepEqual(await evaluate(`Object.values(JSON.parse(localStorage.getItem('pme.batch.v1')).sessionClockOverrides).map(entry => entry.value)`), ['60']);
  await updateInput(input('Camera clock error in seconds'), '');
  await waitFor(`(${input('Camera clock error in seconds')}).getAttribute('aria-invalid') === 'true'`);
  await updateInput(input('Camera clock error in seconds'), '0');
  await waitFor(`(${input('Camera clock error in seconds')}).getAttribute('aria-invalid') === 'false'`);
  await evaluate(`window.syntheticSavedDrafts = ['first', 'second'].map((name, i) => ({ reviewId: String(i + 1).padStart(32, '0'), name: name + '.jpg', uri: 'content://pme-synthetic/' + name, bytes: 2048, hasBackupFile: true, backupBytes: 1024, hasReview: true, suspicious: false, journalEvidence: false }))`);
  await evaluate(`(${button('Refresh saved drafts')}).click()`);
  await waitFor(`!!(${button('Check all saved drafts (2)')}) && document.body.textContent.includes('1024 bytes (1.0 KiB)')`);
  await evaluate(`(${button('Check all saved drafts (2)')}).click()`);
  await waitFor(`!!(${button('Select all checked (2)')})`);
  await evaluate(`(${button('Select all checked (2)')}).click()`);
  await waitFor(`!!(${button('Clear selection (2)')}) && !(${button('Review selected drafts')}).disabled`);
  await evaluate(`(${button('Clear selection (2)')}).click()`);
  await waitFor(`!(${button('Clear selection (2)')}) && (${button('Review selected drafts')}).disabled`);

  // Verify Edit and Remove are on the same row on a mobile viewport, and exercise Save current -> Clear opened -> Load.
  assert.equal(await evaluate(`(() => {
    const [editBtn, removeBtn] = document.querySelectorAll('.sessions li.session-item button');
    return Math.abs(editBtn.getBoundingClientRect().top - removeBtn.getBoundingClientRect().top) < 2;
  })()`), true);
  await evaluate(`${tile('first')}.click()`);
  await waitFor(`!!${detail} && ${detail}.textContent.includes('first.jpg')`);
  await evaluate(`(() => {
    const select = ${assignment};
    Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set.call(select, (${group('First dive')}).dataset.photoGroup);
    select.dispatchEvent(new Event('change', { bubbles: true }));
  })()`);
  await waitFor(containsPhoto('First dive', 'first'));
  await evaluate(`(${button('Save current')}).click()`);
  await waitFor(`document.querySelector('.saved-workspaces summary').textContent.includes('Saved session sets · 1')`);
  await evaluate(`window.confirm = () => true; (${button('Clear opened')}).click()`);
  await waitFor(`document.body.textContent.includes('No sessions yet') && !document.querySelector('.photo-tile')`);
  await evaluate(`document.querySelector('.saved-workspaces').open = true`);
  await evaluate(`(${button('Load')}).click()`);
  await waitFor(`${containsPhoto('First dive', 'first')} && (${override(0)}).value === '60'`);
  assert.equal(await evaluate(`JSON.parse(localStorage.getItem('pme.batch.v1')).moves['content://pme-synthetic/first']`),
    await evaluate(`(${group('First dive')}).dataset.photoGroup`));
  // Verify rename is disabled in individual-file mode, then switch to folder mode and test configurable rename + Prepare & Review.
  assert.equal(await evaluate(`document.querySelector('.rename-config input[type="checkbox"]').disabled`), true);
  await evaluate(`(${button('Choose photo folder')}).click()`);
  await waitFor(`!document.querySelector('.rename-config input[type="checkbox"]').disabled`);
  await evaluate(`(() => {
    const cb = document.querySelector('.rename-config input[type="checkbox"]');
    if (cb && !cb.checked) cb.click();
  })()`);
  await waitFor(`!!document.querySelector('.rename-template-box select')`);
  await evaluate(`(() => {
    const sel = document.querySelector('.rename-template-box select');
    const setter = Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value').set;
    setter.call(sel, 'timestamp_orig');
    sel.dispatchEvent(new Event('change', { bubbles: true }));
  })()`);
  await waitFor(`document.querySelector('.rename-template-box')?.textContent.includes('_first.jpg') && document.querySelector('.rename-template-box')?.textContent.includes('_first.orf')`);
  await evaluate(`(${button('Prepare & Review 2 photo(s)')}).click()`);
  await waitFor(`document.body.textContent.includes('Ready to apply · 2 photo(s)') && document.body.textContent.includes('Will rename 2 JPEG(s) + 1 ORF(s)')`);
  console.log('Session clocks, per-photo draft payloads, undo and redo across clocks, batch draft checks, compact row layout, saved session sets, configurable renaming, and one-tap Prepare & Review passed.');
} finally {
  clearTimeout(timeout);
  browser.kill();
  await closed;
  const [tempRoot, actualProfile, profileStat] = await Promise.all([realpath(tmpdir()), realpath(profile), lstat(profile)]);
  if (profileStat.isSymbolicLink() || dirname(actualProfile).toLowerCase() !== tempRoot.toLowerCase() ||
      !basename(actualProfile).startsWith('pme-assignment-ui-')) throw new Error('Refusing to remove an unexpected browser profile');
  await rm(actualProfile, { recursive: true, force: true, maxRetries: 5 });
}
