// Acceptance-build screen test using uniquely named synthetic photos.
import { isFixturePickerUri, isPhoneFixtureTree, orderedPhoneFixtureUris } from './android-picker-test-scope.js';
const fixture = process.env.PME_UI_DRAFT_ID;
if (!/^[a-f0-9]{32}$/.test(fixture || '')) throw new Error('Select a synthetic fixture');
const prefix = process.env.PME_UI_DRAFT_PREFIX || 'pme-ui';
if (!['pme-ui', 'pme-phone-process'].includes(prefix)) throw new Error('Invalid synthetic fixture prefix');
const expectedDescription = prefix === 'pme-ui' ? 'Synthetic UI recovery' : 'Synthetic phone UI test';
const rescanPhase = process.env.PME_UI_RESCAN_PHASE;
const secondFixture = process.env.PME_UI_SECOND_ID;
const phoneFolder = process.env.PME_PHONE_TEST_FOLDER;
const phonePicker = phoneFolder === 'testexif' && prefix === 'pme-phone-process' && !!secondFixture;
const phoneTree = phonePicker && process.env.PME_PHONE_SELECTION === 'folder';
const uiPrepared = process.env.PME_PHONE_UI_PREPARED === '1';
if (process.env.PME_PHONE_UI_PREPARED && (!uiPrepared || !phoneTree || process.env.PME_PHONE_PREPARE_UI !== '1'))
  throw new Error('UI-prepared continuation requires the opt-in isolated folder harness');
const unassignedId = process.env.PME_UI_UNASSIGNED_ID;
const restorePhase = ['restore', 'resume-restore'].includes(rescanPhase);
const fixtureMediaIds = [process.env.PME_UI_MEDIA_ID, process.env.PME_UI_SECOND_MEDIA_ID];
if (secondFixture && (!rescanPhase || !/^[a-f0-9]{32}$/.test(secondFixture) || secondFixture === fixture))
  throw new Error('Two-photo checks require two distinct synthetic fixtures and a picker phase');
const fixtureNames = (secondFixture ? [fixture, secondFixture] : [fixture]).map(id => `${prefix}-${id}.jpg`);
const folderUri = 'content://com.android.externalstorage.documents/tree/primary%3Atestexif';
const treeFixtureUri = name => `${folderUri}/document/${encodeURIComponent(`primary:testexif/${name}`)}`;
if (phoneTree && (!/^[a-f0-9]{32}$/.test(unassignedId || '') || [fixture, secondFixture].includes(unassignedId)))
  throw new Error('Folder checks require a unique third synthetic JPEG');
const allFixtureNames = phoneTree ? [...fixtureNames, `${prefix}-${unassignedId}.jpg`] : fixtureNames;
const selectedUris = secondFixture ? [process.env.PME_UI_SELECTED_URI, process.env.PME_UI_SECOND_SELECTED_URI] : [process.env.PME_UI_SELECTED_URI];
if (rescanPhase) {
  if ((prefix !== 'pme-ui' && !phonePicker) || (rescanPhase === 'resume-restore' && !phonePicker)
      || !['select', 'selected', 'apply', 'restore', 'resume-restore', 'finish', 'forget'].includes(rescanPhase)
      || process.env.PME_DEFER_RESTORE === '1') throw new Error('Select an isolated emulator or authorized testexif phone picker phase');
  if (phonePicker && (fixtureMediaIds.some(id => !/^[1-9]\d*$/.test(id || '')) || fixtureMediaIds[0] === fixtureMediaIds[1]))
    throw new Error('Use the two distinct fixtureMediaId values from phone fixture creation');
  if (!['select', 'selected'].includes(rescanPhase) && (selectedUris.some((uri, index) => phoneTree
    ? uri !== treeFixtureUri(fixtureNames[index])
    : !isFixturePickerUri(uri, [fixtureNames[index]], phonePicker && phoneFolder, [fixtureMediaIds[index]]))
      || new Set(selectedUris).size !== selectedUris.length))
    throw new Error('Use distinct persisted synthetic document URIs from the selected phase');
}
const originalTime = phonePicker ? '2026:02:24 00:00:05' : '2025:04:13 09:00:00';
const editedTime = phonePicker ? '2026:02:23 23:59:55' : '2025:04:13 08:59:50';
const port = process.env.PME_UI_CDP_PORT || (phonePicker ? '' : '9225');
if (!/^\d{1,5}$/.test(port) || Number(port) === 0 || Number(port) > 65535) throw new Error('Forward the isolated app WebView to a valid local port');
const targets = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
const page = targets.find(target => target.url === 'https://localhost/');
if (!page) throw new Error('App WebView unavailable');
const debuggerPath = new URL(page.webSocketDebuggerUrl).pathname;
if (!/^\/devtools\/page\/[a-zA-Z0-9_-]+$/.test(debuggerPath)) throw new Error('Unexpected WebView debugger path');
const socket = new WebSocket(`ws://127.0.0.1:${port}${debuggerPath}`);
await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
let counter = 0, dialogCount = 0;
const pending = new Map();
socket.onmessage = event => {
  const message = JSON.parse(event.data);
  if (message.method === 'Page.javascriptDialogOpening') {
    const text = message.params.message;
    dialogCount++;
    const restoring = restorePhase ? dialogCount <= fixtureNames.length : !rescanPhase && dialogCount === 3;
    const applying = (!rescanPhase || rescanPhase === 'apply') && dialogCount < 3;
    if (!(restoring && text.includes('Restore the saved original')) && !(applying && text.includes('Apply the reviewed edits')))
      throw new Error('Unexpected confirmation');
    if (applying && !['JPEG and ORF filenames will stay the same', 'No file modification-time correction is planned',
      'Android may update the JPEG file modification time when saving'].every(part => text.includes(part)))
      throw new Error('Apply confirmation must explain filenames and file modification time');
    if (secondFixture && applying && !text.includes('Apply the reviewed edits to 2 photo(s)?'))
      throw new Error('Expected one batch confirmation for both synthetic photos');
    if (secondFixture && restoring && !text.includes(`Restore the saved original for ${fixtureNames[dialogCount - 1]}?`))
      throw new Error('Restore confirmation did not name the expected synthetic photo');
    send('Page.handleJavaScriptDialog', { accept: restoring || dialogCount !== 1 }).catch(() => {});
  }
  if (message.id && pending.has(message.id)) {
    const { resolve, reject } = pending.get(message.id); pending.delete(message.id);
    if (message.error || message.result?.exceptionDetails) reject(new Error(JSON.stringify(message.error || message.result.exceptionDetails)));
    else resolve(message.result);
  }
};
function send(method, params = {}) {
  const id = ++counter;
  return new Promise((resolve, reject) => { pending.set(id, { resolve, reject }); socket.send(JSON.stringify({ id, method, params })); });
}
async function evaluate(expression) { return (await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true })).result.value; }
async function waitFor(expression, detail = 'Apply screen did not reach the expected state') {
  for (let i = 0; i < 100; i++) {
    if (await evaluate(expression)) return;
    await new Promise(resolve => setTimeout(resolve, 300));
  }
  throw new Error(detail);
}
const batch = "JSON.parse(localStorage.getItem('pme.batch.v1'))";
const marker = "JSON.parse(localStorage.getItem('pme.sourceMutation.v1'))";
const uris = JSON.stringify(selectedUris);
const sameUris = expression => `(() => { const actual = ${expression}; return Array.isArray(actual)
  && actual.length === ${fixtureNames.length} && ${uris}.every(uri => actual.includes(uri)); })()`;
const button = label => `[...document.querySelectorAll('button')].find(b => b.textContent.trim() === ${JSON.stringify(label)})`;
const enabled = label => `(${button(label)})?.disabled === false`;
const visiblePhotoCount = "document.querySelectorAll('.photo-tile').length";
const visiblePhotos = `${visiblePhotoCount} === ${fixtureNames.length} && ${JSON.stringify(fixtureNames)}.every(name =>
  [...document.querySelectorAll('.photo-tile')].some(tile => tile.querySelector('span[title]')?.textContent.trim() === name))`;
const resumeButton = phoneTree ? 'Resume last folder' : 'Resume saved photos';
const rescanButton = phoneTree ? 'Rescan current folder' : 'Rescan selected photos';
const forgetButton = phoneTree ? 'Forget saved folder' : 'Forget saved photos';
const savedFolderSelection = `(() => {
  const saved = ${batch};
  const fixtures = ${JSON.stringify(allFixtureNames.map(treeFixtureUri))};
  const sessions = JSON.parse(localStorage.getItem('pme.sessions.v1')) || [];
  const session = sessions[0];
  const key = session && JSON.stringify([session.origin?.sourceType, session.origin?.sourceId || '', session.origin?.recordId]);
  return saved?.folderUri === ${JSON.stringify(folderUri)} && !saved.photoUris
    && fixtures.every(uri => saved.sources?.filter(source => source.uri === uri).length === 1)
    && (${uiPrepared ? `sessions.length === 1 && session.origin?.sourceType === 'manual'
      && session.site === ${JSON.stringify(`Synthetic acceptance ${fixture}`)} && !session.start?.localWallTime
      && !session.durationSeconds && session.description === ${JSON.stringify(expectedDescription)}
      && session.gps?.latitude === -12.345678 && session.gps?.longitude === -45.123456
      && Object.entries(saved.moves ?? {}).every(([uri, move]) => move === '' || fixtures.slice(0, 2).includes(uri) && move === key)`
      : "sessions.length === 0 && Object.values(saved.moves ?? {}).every(move => move === '')"});
})()`;
const rescanPanel = "[...document.querySelectorAll('section[role=alert]')].some(e => e.querySelector('strong')?.textContent === 'Rescan required')";
async function click(label) {
  await waitFor(enabled(label), `Unavailable button: ${label}`);
  await evaluate(`(${button(label)}).click()`);
}
async function assertState(expression, detail) {
  if (!await evaluate(expression)) throw new Error(detail);
}
async function checkSelected() {
  if (phoneTree) {
    await assertState(savedFolderSelection, 'The saved folder must be testexif with all three synthetic JPEGs and no photo assignments');
  } else {
    await assertState(sameUris(`(${batch})?.photoUris`), 'The saved selection must contain only the synthetic documents');
  }
}
async function checkMutation(kind, cold = false) {
  const matches = `(() => {
    const value = ${marker}, saved = ${batch};
    return value?.kind === ${JSON.stringify(kind)} && value.settled === true
      && value.fallback === false && ${sameUris('value.uris')} && ${sameUris('saved?.needsRescan')};
  })()`;
  await waitFor(`${matches} && ${rescanPanel} && (${button('Preview changes & continue')})?.disabled === true
      && !(${button('Recheck sources')})${cold ? ` && ${enabled(resumeButton)} && !(${visiblePhotoCount})` : ''}`,
    `Expected a settled ${kind} marker, durable rescan lock, and unavailable preview${cold ? ' after cold restart' : ''}`);
}
async function checkPreview(time) {
  if (phoneTree) await checkSelected();
  else await waitFor(visiblePhotos, 'The selected synthetic documents did not appear');
  await click('Preview changes & continue');
  const text = JSON.stringify(`Current capture time: ${time}.123`);
  if (phoneTree) {
    const review = `(${button('Preview changes & continue')}).closest('section')`;
    const next = `[...(${review}).querySelectorAll('[aria-label="Review pages"] button')].find(b => b.textContent === 'Next')`;
    const remaining = new Set(allFixtureNames);
    await waitFor(enabled('Recheck sources'), 'The folder review snapshot did not appear');
    for (let page = 0; page < 100 && remaining.size; page++) {
      const rows = await evaluate(`[...(${review}).querySelectorAll('li')].map(row => {
        const name = row.querySelector('strong')?.textContent;
        if (!${JSON.stringify(allFixtureNames)}.includes(name)) return null;
        const time = name === ${JSON.stringify(allFixtureNames[2])} ? ${JSON.stringify(`Current capture time: ${originalTime}.123`)} : ${text};
        return [...row.querySelectorAll('span')].some(span => span.textContent === time) ? name : null;
      }).filter(Boolean)`);
      for (const name of rows) remaining.delete(name);
      if (!remaining.size || !await evaluate(`(${next})?.disabled === false`)) break;
      const pageLabel = `(${review}).querySelector('[aria-label="Review pages"] span').textContent`;
      const previous = await evaluate(pageLabel);
      await evaluate(`(${next}).click()`);
      await waitFor(`(${pageLabel}) !== ${JSON.stringify(previous)}`, 'The folder review page did not advance');
    }
    if (remaining.size) throw new Error('Folder review did not show the expected capture time for every synthetic JPEG');
    await assertState(`!(${button('Apply reviewed edits')})`, 'The folder snapshot must not offer Apply');
    return;
  }
  const rowWithTime = `${JSON.stringify(fixtureNames)}.every(name => [...document.querySelectorAll('li')].some(row =>
    row.querySelector('strong')?.textContent === name && [...row.querySelectorAll('span')].some(span => span.textContent === ${text})))`;
  await waitFor(`${enabled('Recheck sources')} && ${rowWithTime}`, `The synthetic preview did not show EXIF time ${time}.123`);
  await assertState(`document.body.innerText.includes('This snapshot estimates changes') && !(${button('Apply reviewed edits')})`,
    'A preliminary snapshot must describe its estimates and offer no Apply action');
}
async function rescanAndPreview(time) {
  await click(rescanButton);
  await waitFor(`!(${rescanPanel}) && (${marker}) === null && (${batch})?.needsRescan?.length === 0
      && ${uris}.every(uri => (${batch})?.moves?.[uri] === '') && ${enabled('Preview changes & continue')}`,
    'A fresh scan must clear the durable lock and leave the synthetic photo unassigned');
  await checkPreview(time);
}
async function restoreFixture(name = fixtureNames[0]) {
  const written = `[...document.querySelectorAll('li')].find(e=>e.querySelector('strong')?.textContent === ${JSON.stringify(name)} && e.textContent.includes('Write record · check status'))`;
  const rowButton = label => `[...(${written})?.querySelectorAll('button') || []].find(b => b.textContent.trim() === ${JSON.stringify(label)})`;
  const check = rowButton('Check write record');
  const restore = rowButton('Restore original backup');
  const completed = `!!(${written})?.textContent.includes('Write record: Edit completed')`;
  const readError = `(${written})?.querySelector('span.error')?.textContent`;
  for (let attempt = 0; attempt < 5; attempt++) {
    await waitFor(`(${check})?.disabled === false`, `Unavailable write record for ${name}`);
    await evaluate(`(${check}).click()`);
    await new Promise(resolve => setTimeout(resolve, 300));
    await waitFor(`(${check})?.disabled === false && (${completed} || !!(${readError}))`, `Could not check the write record for ${name}`);
    if (await evaluate(completed)) break;
    if (await evaluate(readError) !== 'A draft operation is already running' || attempt === 4)
      throw new Error(`The write record for ${name} could not be verified as committed`);
    await new Promise(resolve => setTimeout(resolve, 450));
  }
  await waitFor(`(${restore})?.disabled === false`, `Unavailable restore action for ${name}`);
  await evaluate(`(${restore}).click()`);
  await waitFor(`document.body.innerText.includes('Original photo restored and checked')${secondFixture ? ` && (${marker})?.settled === true` : ''}`);
}
try {
  await send('Page.enable');
  if (rescanPhase === 'select') {
    await assertState(`(${batch}) === null && (${marker}) === null`, 'Start with an isolated app without a saved photo selection');
    await click(phoneTree ? 'Choose photo folder' : 'Select photos');
    console.log(phoneTree ? 'Choose Internal storage > testexif in the Android folder picker.'
      : `Select only ${fixtureNames.join(' and ')} together ${phonePicker ? 'from Internal storage/testexif or its Images album' : 'in the Android Images picker'}`);
  } else if (rescanPhase === 'selected') {
    if (phoneTree) {
      await waitFor(`${savedFolderSelection} && (${marker}) === null`, 'Select Internal storage/testexif with persistent access and all three synthetic fixtures');
      const picked = fixtureNames.map(treeFixtureUri);
      if (!picked.every((uri, index) => isPhoneFixtureTree(uri, fixtureNames[index]))) throw new Error('Unexpected synthetic folder documents');
      console.log(JSON.stringify(picked));
    } else {
      await waitFor(`${visiblePhotos} && (${batch})?.photoUris?.length === ${fixtureNames.length} && (${marker}) === null`, 'Select only the synthetic fixtures with persistent access');
      const picked = await evaluate(`(${batch}).photoUris`);
      if (phonePicker) {
        await assertState(`Array.from(document.querySelectorAll('p[role=status]')).some(status =>
          status.textContent.startsWith('2 photo(s) selected. Selection can be resumed after restarting.'))`,
        'The phone picker must return exactly two supported photos with nothing skipped');
        const ordered = orderedPhoneFixtureUris(picked, fixtureNames, fixtureMediaIds);
        if (!ordered) throw new Error('Selections must match the two fixture documents exactly');
        console.log(JSON.stringify(ordered));
      } else if (picked.some(uri => !isFixturePickerUri(uri, fixtureNames)) || new Set(picked).size !== fixtureNames.length) {
        throw new Error('Select the synthetic fixtures through the supported document picker');
      } else {
        console.log(secondFixture ? JSON.stringify(picked) : picked[0]);
      }
    }
  } else if (restorePhase) {
    await checkSelected();
    if (rescanPhase === 'resume-restore' && await evaluate(`(${marker}) === null`)) {
      await assertState(`(${batch})?.needsRescan?.length === 0 && !(${rescanPanel})
        && ${uris}.every(uri => (${batch})?.moves?.[uri] === '')`, 'The previously rescanned synthetic selection must have no pending recheck');
      if (await evaluate(enabled(resumeButton))) await click(resumeButton);
      await checkPreview(editedTime);
    } else {
      await checkMutation('batch', true);
      await rescanAndPreview(editedTime);
    }
    await click('Refresh saved drafts');
    for (const name of fixtureNames) await restoreFixture(name);
    await checkMutation('restore');
    if (dialogCount !== fixtureNames.length) throw new Error('Expected a separate restore confirmation per photo');
    console.log(rescanPhase === 'resume-restore' ? 'Verified edited metadata and restored both photos. Restore created a new lock.'
      : 'Apply lock survived restart. Rescanned edited metadata and verified restore created a new lock.');
  } else if (rescanPhase === 'finish') {
    await checkSelected();
    await checkMutation('restore', true);
    await rescanAndPreview(originalTime);
    console.log('Restore lock survived restart. Rescanned the original capture time and cleared the lock.');
  } else if (rescanPhase === 'forget') {
    await checkSelected();
    await assertState(`(${marker}) === null && (${batch}).needsRescan?.length === 0`, 'Verify the post-restore scan before forgetting the fixture');
    await click(forgetButton);
    await waitFor(`(${batch}) === null && (${marker}) === null && !(${button(forgetButton)})`);
    console.log('Forgot the synthetic selection');
  } else {
    if (rescanPhase === 'apply') {
      await checkSelected();
      if (uiPrepared) await assertState(`Object.entries((${batch}).moves ?? {}).filter(([,move])=>move!=='').length===2
        && ${uris}.every(uri=>!!(${batch}).moves?.[uri])`, 'Only the two UI-prepared photos may be assigned before Apply');
      await assertState(`(${marker}) === null && (${batch}).needsRescan?.length === 0`, 'The synthetic selection must begin without a mutation lock');
      if (await evaluate(enabled(resumeButton))) await click(resumeButton);
      await checkPreview(originalTime);
    }
    await click('Refresh saved drafts');
    for (const name of fixtureNames) {
      const row = `[...document.querySelectorAll('li')].find(e=>e.querySelector('strong')?.textContent === ${JSON.stringify(name)} && e.textContent.includes('Saved draft'))`;
      const checkAgain = `[...(${row})?.querySelectorAll('button') || []].find(b=>b.textContent.trim()==='Check again')`;
      await waitFor(`(${checkAgain})?.disabled === false`);
      await evaluate(`(${checkAgain}).click()`);
      await waitFor(`!!(${row})?.textContent.includes('Original and private copies checked') && (${checkAgain})?.disabled === false`);
      await evaluate(`(${row}).querySelector('input[type=checkbox]').click()`);
    }
    await click('Review selected drafts');
    const reviewed = `document.querySelector('[aria-label="Reviewed batch"]')`;
    const exactRows = (panel, requiredText) => `(() => {
      const rows = [...(${panel})?.querySelectorAll('li') || []];
      return rows.length === ${fixtureNames.length} && ${JSON.stringify(fixtureNames)}.every(name => rows.some(row =>
        row.querySelector('strong')?.textContent === name && ${JSON.stringify(requiredText)}.every(text => row.textContent.includes(text))));
    })()`;
    await waitFor(exactRows(reviewed, ['Prepared EXIF capture time', `XMP description: ${expectedDescription}`,
      ...(phonePicker ? ['EXIF GPS: Replace with -12.345678, -45.123456'] : []),
      ...(uiPrepared ? ['Prepared EXIF capture time: 2026:02:23 23:59:55.123', 'Asia/Singapore', '+08:00'] : [])]));
    const reviewedText = await evaluate(`(${reviewed}).textContent`);
    for (const part of ['Prepared EXIF capture time', `XMP description: ${expectedDescription}`, 'JPEG and ORF filenames stay the same',
      'No file modification-time correction is planned', 'Android may update the JPEG file modification time when saving'])
      if (!reviewedText.includes(part)) throw new Error(`Reviewed edit detail missing: ${part}`);
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Apply reviewed edits').click()");
    if (dialogCount !== 1 || await evaluate("!!document.querySelector('[aria-label=\"Batch results\"]')")) throw new Error('Declined confirmation did not leave the review unchanged');
    if (rescanPhase === 'apply') await assertState(`(${marker}) === null && ${enabled('Recheck sources')}`, 'Declining apply must preserve the current preview and leave no marker');
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Apply reviewed edits').click()");
    await waitFor(exactRows(`document.querySelector('[aria-label="Batch results"]')`, ['Edited and checked', 'Gallery scan completed']));
    await waitFor("![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check saved batches').disabled");
    await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='Check saved batches').click()");
    await waitFor(`(() => { const history = document.querySelector('[aria-label="Saved batches"]');
      return history && ${JSON.stringify(fixtureNames)}.every(name => history.textContent.includes(name)) && history.textContent.includes('Edited and checked'); })()`);
    if (rescanPhase === 'apply') {
      if (dialogCount !== 2) throw new Error('Expected declined and accepted write confirmations');
      await checkMutation('batch');
      console.log('Verified the write result and rescan lock. Cold restart before the restore phase.');
    } else if (process.env.PME_DEFER_RESTORE === '1') {
      if (dialogCount !== 2) throw new Error('Expected declined and accepted write confirmations');
      console.log('Declined and confirmed apply; saved batch history is visible');
    } else {
      await restoreFixture();
      if (dialogCount !== 3) throw new Error('Expected explicit write and restore confirmations');
      console.log('Declined and confirmed apply; checked result and restored synthetic photo');
    }
  }
} finally { socket.close(); }
