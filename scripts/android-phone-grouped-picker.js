// Run against a fresh, isolated phone-acceptance install. Only synthetic files are written.
import { execFileSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { createInterface } from 'node:readline/promises';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { instrumentationFailureDetails, passedInstrumentationTest } from './android-instrumentation-result.js';
import { isPhoneFixtureTree, orderedPhoneFixtureUris } from './android-picker-test-scope.js';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, PME_PHONE_TEST_FOLDER: folder, PME_PHONE_SELECTION: selection = 'files' } = process.env;
const folderSelection = selection === 'folder';
const prepareUiOnly = process.env.PME_PHONE_PREPARE_UI === '1';
if (process.env.PME_PHONE_PREPARE_UI && !prepareUiOnly) throw new Error('PME_PHONE_PREPARE_UI must be 1 when supplied');
const fixtureCount = folderSelection ? 3 : 2;
const [mode, ...existingIds] = process.argv.slice(2);
const uiContinuation = ['--resume-ui-prepared', '--resume-ui-restore', '--resume-ui-finish'].includes(mode);
const resume = ['--resume-provisioning', '--resume-restore', '--resume-ui-prepared', '--resume-ui-restore', '--resume-ui-finish'].includes(mode) && existingIds.length === fixtureCount && new Set(existingIds).size === fixtureCount
  && existingIds.every(id => /^[a-f0-9]{32}$/.test(id));
if ((!(mode === '--run' && existingIds.length === 0) && !resume) || !adb || !serial || folder !== 'testexif'
    || !['files', 'folder'].includes(selection) || !process.stdin.isTTY)
  throw new Error('Use --run, --resume-provisioning, --resume-restore or an opt-in --resume-ui-prepared/--resume-ui-restore/--resume-ui-finish in a terminal with ANDROID_ADB, ANDROID_SERIAL and PME_PHONE_TEST_FOLDER=testexif set. Continuations require both edit fixture IDs in order, plus the third unassigned fixture ID with PME_PHONE_SELECTION=folder.');
const resumeRestore = mode === '--resume-restore';
if ((prepareUiOnly && (!folderSelection || (mode !== '--run' && !uiContinuation))) || (uiContinuation && !prepareUiOnly))
  throw new Error('UI draft preparation requires PME_PHONE_PREPARE_UI=1, PME_PHONE_SELECTION=folder and --run or an explicit --resume-ui-* continuation');

const namespace = 'cc.fishese.photometadataeditor';
const app = `${namespace}.phoneacceptance`;
const testApp = `${app}.test`;
const runner = `${testApp}/androidx.test.runner.AndroidJUnitRunner`;
const component = `${app}/${namespace}.MainActivity`;
const uiScript = fileURLToPath(new URL('./android-batch-apply-ui-check.js', import.meta.url));
const fixtureIds = resume ? existingIds : Array.from({ length: fixtureCount }, () => randomBytes(16).toString('hex'));
const fixtures = fixtureIds.map(id => {
  const stem = `pme-phone-process-${id}`;
  return { id, name: `${stem}.jpg`, privateRoot: `cache/${stem}`, mediaId: null, originalHash: null };
});
const [first, second, unassigned] = fixtures;
const editFixtures = [first, second];
let phase = 'isolated install checks';
let forwardPort;
const terminal = createInterface({ input: process.stdin, output: process.stdout });

function assert(condition, detail) {
  if (!condition) throw new Error(detail);
}

function device(...args) {
  try {
    return execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 1024 * 1024, timeout: 150_000 });
  } catch (error) {
    const details = args[0] === 'shell' && args[2] === 'instrument' ? instrumentationFailureDetails(String(error.stdout || '')) : '';
    throw new Error(`ADB ${args[0]} command failed${details ? ` (${details})` : ''}`);
  }
}

function instrument(testClass, method, ...extra) {
  const className = `${namespace}.${testClass}`;
  const result = device('shell', 'am', 'instrument', '-w', '-r', '-e', 'pmePhoneTest', 'true',
    '-e', 'pmePhoneTestFolder', 'testexif', '-e', 'pmeFixtureId', first.id, '-e', 'pmeSecondId', second.id,
    ...(unassigned ? ['-e', 'pmeUnassignedId', unassigned.id] : []),
    ...extra, '-e', 'class', `${className}#${method}`, runner).toString();
  if (!passedInstrumentationTest(result, className, method)) {
    const details = instrumentationFailureDetails(result);
    throw new Error(`Instrumentation did not complete and pass ${method}${details ? ` (${details})` : ''}`);
  }
  return result;
}

function grouped(method, ...extra) {
  return instrument('PhoneProviderRestartInstrumentedTest', method, ...extra);
}

function status(result, key) {
  const line = result.split(/\r?\n/).find(value => value.startsWith(`INSTRUMENTATION_STATUS: ${key}=`));
  return line?.slice(`INSTRUMENTATION_STATUS: ${key}=`.length);
}

function hashFixture(fixture, privateOriginal = false) {
  const bytes = privateOriginal
    ? device('exec-out', 'run-as', app, 'cat', `${fixture.privateRoot}/original.jpg`)
    : device('exec-out', 'cat', `/storage/emulated/0/testexif/${fixture.name}`);
  assert(bytes[0] === 0xff && bytes[1] === 0xd8, `Independent file read did not return fixture ${fixture.name}`);
  return createHash('sha256').update(bytes).digest('hex');
}

function removeForward() {
  if (!forwardPort) return;
  const port = forwardPort;
  forwardPort = undefined;
  device('forward', '--remove', `tcp:${port}`);
}

async function openWebView() {
  removeForward();
  device('shell', 'am', 'force-stop', app);
  const launched = device('shell', 'am', 'start', '-W', '-n', component).toString();
  assert(/^Status: ok\r?$/m.test(launched), 'Could not start isolated acceptance activity');
  const pid = device('shell', 'pidof', app).toString().trim();
  assert(/^[1-9]\d*$/.test(pid), 'Expected one isolated acceptance app PID');
  const port = device('forward', 'tcp:0', `localabstract:webview_devtools_remote_${pid}`).toString().trim();
  assert(/^\d{1,5}$/.test(port) && Number(port) > 0 && Number(port) <= 65535, 'Could not forward the isolated WebView');
  forwardPort = port;
  const endpoint = `http://127.0.0.1:${forwardPort}/json`;
  for (let attempt = 0; attempt < 60; attempt++) {
    try {
      const targets = await (await fetch(endpoint, { signal: AbortSignal.timeout(750) })).json();
      if (targets.some(target => target.url === 'https://localhost/')) return;
    } catch { /* The isolated WebView can take a moment to start. */ }
    await delay(250);
  }
  throw new Error('The isolated WebView did not start');
}

function runUi(name, selected = []) {
  try {
    return execFileSync(process.execPath, [uiScript], {
      encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 180_000,
      env: { ...process.env, PME_UI_DRAFT_ID: first.id, PME_UI_SECOND_ID: second.id, PME_UI_DRAFT_PREFIX: 'pme-phone-process',
        PME_UI_RESCAN_PHASE: name, PME_UI_CDP_PORT: forwardPort, PME_UI_MEDIA_ID: first.mediaId, PME_UI_SECOND_MEDIA_ID: second.mediaId,
        PME_PHONE_SELECTION: selection, PME_UI_UNASSIGNED_ID: unassigned?.id || '',
        PME_PHONE_UI_PREPARED: uiContinuation ? '1' : '',
        PME_UI_SELECTED_URI: selected[0] || '', PME_UI_SECOND_SELECTED_URI: selected[1] || '', PME_DEFER_RESTORE: '0' },
    }).trim();
  } catch (error) {
    const assertion = error.stderr?.match(/^Error: ([^\r\n]+)$/m)?.[1];
    throw new Error(`WebView phase ${name} failed${assertion ? ` (${assertion})` : ''}`);
  }
}

function checkOrderedSelection(selected) {
  if (folderSelection) {
    assert(Array.isArray(selected) && selected.length === editFixtures.length
      && editFixtures.every((fixture, index) => isPhoneFixtureTree(selected[index], fixture.name)), 'Actual folder document URI validation failed');
    return;
  }
  const ordered = orderedPhoneFixtureUris(selected, fixtures.map(fixture => fixture.name), fixtures.map(fixture => fixture.mediaId));
  assert(ordered?.every((uri, index) => uri === selected[index]), 'Actual picker URI validation failed');
}

function checkDistinctFixtures() {
  assert(new Set(fixtures.map(fixture => fixture.mediaId)).size === fixtureCount
    && new Set(fixtures.map(fixture => fixture.originalHash)).size === fixtureCount, 'The fixtures must have distinct media IDs and original bytes');
}

function checkUnassigned() {
  if (unassigned)
    assert(hashFixture(unassigned) === unassigned.originalHash, 'The unassigned synthetic JPEG differs from its original bytes');
}

function readCommittedSelection(uiPrepared = false) {
  const selected = [];
  for (const fixture of fixtures) {
    const readPrivate = file => device('exec-out', 'run-as', app, 'cat', `${fixture.privateRoot}/${file}`).toString();
    fixture.mediaId = /^content:\/\/media\/(?:external_primary|external)\/(?:images\/media|file)\/([1-9]\d*)$/.exec(readPrivate('media-uri.txt'))?.[1];
    assert(fixture.mediaId, `Invalid saved fixture MediaStore ID for ${fixture.name}`);
    fixture.originalHash = hashFixture(fixture, true);
    if (fixture !== unassigned) selected.push(uiPrepared
      ? `content://com.android.externalstorage.documents/tree/primary%3Atestexif/document/${encodeURIComponent(`primary:testexif/${fixture.name}`)}`
      : readPrivate('selected-uri.txt'));
  }
  checkDistinctFixtures();
  checkOrderedSelection(selected);
  return selected;
}

function uiEvidence(method) {
  return grouped(method, '-e', 'pmeUiPrepared', 'true', '-e', 'pmeFirstOriginalHash', first.originalHash,
    '-e', 'pmeSecondOriginalHash', second.originalHash, '-e', 'pmeUnassignedOriginalHash', unassigned.originalHash);
}

async function continueUiPrepared() {
  phase = 'loading only the three saved synthetic originals';
  const selected = readCommittedSelection(true);
  if (mode === '--resume-ui-prepared') {
    phase = 'exact URI, name, original hash and staged metadata validation of UI-prepared drafts';
    uiEvidence('verifyUiPreparedDrafts');
    for (const fixture of fixtures)
      assert(hashFixture(fixture) === fixture.originalHash, `Prepared-run original differs for ${fixture.name}`);
    phase = 'real UI review, declined confirmation and confirmed two-photo Apply';
    await openWebView();
    console.log(runUi('apply', selected));
    removeForward();
  }
  if (mode !== '--resume-ui-finish') {
    phase = 'verification of UI-created review IDs, confirmed batch, committed journals and edited metadata';
    const edits = uiEvidence('verifyUiPreparedEdits');
    for (const fixture of editFixtures) {
      const expected = status(edits, `fixtureEditedSha256_${fixture.id}`);
      assert(/^[a-f0-9]{64}$/.test(expected || '') && expected !== fixture.originalHash && hashFixture(fixture) === expected,
        `Independent edited-file hash differs for ${fixture.name}`);
    }
    checkUnassigned();
    phase = 'cold restart, edited rescan and real UI restoration of both generated photos';
    await openWebView();
    console.log(runUi(mode === '--resume-ui-restore' ? 'resume-restore' : 'restore', selected));
    removeForward();
  }
  phase = 'both RESTORED journals, exact original bytes and retained private evidence';
  uiEvidence('verifyUiRestoredDrafts');
  for (const fixture of fixtures)
    assert(hashFixture(fixture) === fixture.originalHash, `Independent restored-file hash differs for ${fixture.name}`);
  phase = 'cold restart and restored metadata rescan';
  await openWebView();
  console.log(runUi('finish', selected));
  removeForward();
  for (const fixture of fixtures)
    assert(hashFixture(fixture) === fixture.originalHash, `Post-rescan original differs for ${fixture.name}`);
  phase = 'verified cleanup requiring both RESTORED journals and all three original hashes';
  uiEvidence('verifyAndRemoveUiRestoredFixtures');
  phase = 'temporary acceptance package removal after successful UI edit and restore';
  for (const packageName of [testApp, app])
    assert(device('uninstall', packageName).toString().trim() === 'Success', `Could not remove ${packageName}`);
  console.log('UI-created drafts were reviewed, confirmed, applied and restored. Edited hashes matched staged bytes; all three original hashes matched after restoration. Only the three verified generated JPEGs and isolated acceptance packages were removed.');
}

async function provisionAndApply() {
  console.log(`Run fixtures: ${fixtures.map(fixture => fixture.name).join(', ')}${unassigned ? ` (${unassigned.name} is unassigned)` : ''}`);
  if (mode === '--resume-provisioning') {
    phase = 'verification of the interrupted provisioning run';
    grouped('resumeEmptyGroupedPickerRun');
  } else {
    grouped('beginGroupedPickerRun');
    phase = 'original-photo permission and exact folder grant';
    console.log('On the phone, allow access to photos and their original location metadata for the isolated acceptance app.');
    instrument('PhoneTestFolderInstrumentedTest', 'requestOriginalPhotoPermission');
    console.log('Select Internal storage > testexif and confirm only that folder.');
    instrument('PhoneTestFolderInstrumentedTest', 'selectAuthorizedTestFolder');
  }

  phase = 'synthetic fixture creation';
  for (const fixture of fixtures) {
    const result = grouped('createGroupedPickerFixture', '-e', 'pmeItemId', fixture.id);
    assert(status(result, 'fixtureName') === fixture.name, 'Unexpected created fixture name');
    fixture.mediaId = status(result, 'fixtureMediaId');
    assert(/^[1-9]\d*$/.test(fixture.mediaId || ''), 'Invalid fixture MediaStore ID');
    fixture.originalHash = hashFixture(fixture, true);
    assert(hashFixture(fixture) === fixture.originalHash, `Shared original differs for ${fixture.name}`);
  }
  checkDistinctFixtures();

  phase = folderSelection ? 'actual Android folder picker' : 'actual Android multi-select picker';
  await openWebView();
  console.log(runUi('select'));
  await terminal.question(folderSelection ? 'Press Enter after confirming Internal storage > testexif and returning to the app. '
    : 'Press Enter after you have selected exactly those two photos together and returned to the app. ');
  const selected = JSON.parse(runUi('selected'));
  checkOrderedSelection(selected);
  if (prepareUiOnly) {
    phase = 'real manual session, assignment, review and private draft preparation UI';
    const driver = fileURLToPath(new URL('./android-phone-prepare-ui-check.js', import.meta.url));
    console.log(execFileSync(process.execPath, [driver], {
      encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 240_000,
      env: { ...process.env, PME_UI_CDP_PORT: forwardPort, PME_UI_DRAFT_ID: first.id,
        PME_UI_SECOND_ID: second.id, PME_UI_UNASSIGNED_ID: unassigned.id },
    }).trim());
    for (const fixture of fixtures)
      assert(hashFixture(fixture) === fixture.originalHash, `Preparing drafts changed original ${fixture.name}`);
    removeForward();
    phase = 'verified real UI draft and exact synthetic fixture cleanup';
    grouped('verifyAndRemoveUiPreparedFixtures', '-e', 'pmeUiPrepared', 'true',
      '-e', 'pmeFirstOriginalHash', first.originalHash, '-e', 'pmeSecondOriginalHash', second.originalHash,
      '-e', 'pmeUnassignedOriginalHash', unassigned.originalHash);
    console.log('Real UI prepared exactly two private drafts. All three shared synthetic JPEGs remained byte-identical. Native cleanup verified exact draft source URIs, names, identities and hashes, discarded only those drafts and removed only the three generated JPEGs. No Apply was requested.');
    phase = 'temporary preparation acceptance app removal';
    for (const packageName of [testApp, app])
      assert(device('uninstall', packageName).toString().trim() === 'Success', `Could not remove ${packageName}`);
    return null;
  }
  removeForward();

  phase = 'draft preparation with persisted picker grants';
  for (const [index, fixture] of editFixtures.entries())
    grouped('prepareGroupedPickerDraft', '-e', 'pmeItemId', fixture.id, '-e', 'pmeSelectedUri', selected[index]);

  phase = 'foreground two-photo apply';
  await openWebView();
  console.log(runUi('apply', selected));
  removeForward();
  return selected;
}

try {
  assert(device('get-state').toString().trim() === 'device', 'The specified device is unavailable');
  const instrumentations = device('shell', 'pm', 'list', 'instrumentation', app).toString().split(/\r?\n/);
  assert(instrumentations.includes(`instrumentation:${runner} (target=${app})`), 'Install the isolated acceptance APK and its matching test APK');
  if (uiContinuation) {
    await continueUiPrepared();
  } else {
  const freshSelection = resumeRestore ? null : await provisionAndApply();

  if (!prepareUiOnly) {

  phase = 'verification of both committed edits';
  const edits = grouped('verifyGroupedPickerEdits');
  const selected = resumeRestore ? readCommittedSelection() : freshSelection;
  for (const fixture of editFixtures) {
    const expected = status(edits, `fixtureEditedSha256_${fixture.id}`);
    assert(/^[a-f0-9]{64}$/.test(expected || '') && hashFixture(fixture) === expected && expected !== fixture.originalHash,
      `Independent edited-file hash differs for ${fixture.name}`);
  }
  checkUnassigned();

  phase = 'cold restart, edited rescan and UI restore';
  await openWebView();
  console.log(runUi(resumeRestore ? 'resume-restore' : 'restore', selected));

  phase = 'cold restart and restored rescan';
  await openWebView();
  console.log(runUi('finish', selected));
  removeForward();

  phase = 'independent exact restoration';
  for (const fixture of fixtures)
    assert(hashFixture(fixture) === fixture.originalHash, `Independent restored-file hash differs for ${fixture.name}`);

  phase = 'verified shared fixture cleanup';
  grouped('verifyAndRemoveGroupedPickerFixtures', '-e', 'pmeFirstOriginalHash', first.originalHash, '-e', 'pmeSecondOriginalHash', second.originalHash,
    ...(unassigned ? ['-e', 'pmeUnassignedOriginalHash', unassigned.originalHash] : []));
  console.log('Both restored JPEGs matched their distinct original SHA-256 hashes. The verified shared fixtures were removed.');
  if (unassigned) console.log('The unassigned JPEG matched its original SHA-256 before Apply, after Apply and after Restore.');
  phase = 'temporary acceptance app removal';
  for (const packageName of [testApp, app])
    assert(device('uninstall', packageName).toString().trim() === 'Success', `Could not remove ${packageName}`);
  console.log('The temporary acceptance app and instrumentation packages were removed.');
  }
  }
} catch (error) {
  console.error(`${phase}: ${error.message}. Keep the isolated app and any remaining fixtures ${fixtures.map(fixture => fixture.name).join(', ')} for review.`);
  process.exitCode = 1;
} finally {
  terminal.close();
  try { removeForward(); } catch { /* A disconnected device can leave only the temporary debugger forward. */ }
}
