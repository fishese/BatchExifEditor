// Synthetic test files in app-private cache only.
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
if (!adb || !serial) throw new Error('Select an emulator');
const pkg = 'cc.fishese.photometadataeditor', id = randomBytes(16).toString('hex');
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString();
const assertPassed = (result, method) => {
  if (!result.includes(`INSTRUMENTATION_STATUS: test=${method}`) || !result.includes('INSTRUMENTATION_STATUS_CODE: 0') ||
      /INSTRUMENTATION_STATUS_CODE: -(?:2|4)\b/.test(result) || !result.includes('OK (1 test)'))
    throw new Error(`${method} failed or was skipped: ${result}`);
};
const assertKilled = (result, method) => {
  if (!result.includes(`INSTRUMENTATION_STATUS: test=${method}`) || !result.includes('INSTRUMENTATION_STATUS_CODE: 1') ||
      /INSTRUMENTATION_STATUS_CODE: -(?:2|4)\b/.test(result) || !result.includes('INSTRUMENTATION_RESULT: shortMsg=Process crashed.'))
    throw new Error(`${method} did not show the expected process termination: ${result}`);
};
for (const method of ['prepare', 'inspectAfterRestart']) {
  if (method === 'inspectAfterRestart') run(['shell', 'am', 'force-stop', pkg]);
  const result = run(['shell', 'am', 'instrument', '-w', '-r', '-e', 'pmeReviewRestartId', id, '-e', 'class',
    `${pkg}.DraftReviewRestartInstrumentedTest#${method}`, '-e', 'pmeJournalRestart', 'true', `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]);
  assertPassed(result, method);
  console.log(`${method}: passed`);
}
for (const interruptRestore of [false, true]) {
  const writeId = randomBytes(16).toString('hex');
  const invoke = method => run(['shell', 'am', 'instrument', '-w', '-r', '-e', 'pmeReviewRestartId', writeId,
    '-e', 'class', `${pkg}.DraftReviewRestartInstrumentedTest#${method}`, `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]);
  const prepared = invoke('prepare');
  assertPassed(prepared, 'prepare');
  for (const method of interruptRestore ? ['killDuringWrite', 'killDuringRestore'] : ['killDuringWrite']) {
    let result = '';
    try { result = invoke(method); } catch (error) { result = String(error.stdout || '') + String(error.stderr || ''); }
    assertKilled(result, method);
    if (!run(['get-state']).includes('device')) throw new Error('Emulator unavailable after interruption');
  }
  const recovered = invoke('recoverAfterKill');
  assertPassed(recovered, 'recoverAfterKill');
  console.log(interruptRestore ? 'write and restore interruptions: recovered' : 'write interruption: recovered');
}

const cleanupId = randomBytes(16).toString('hex');
const cleanup = method => run(['shell', 'am', 'instrument', '-w', '-r', '-e', 'pmeReviewRestartId', cleanupId,
  '-e', 'class', `${pkg}.DraftReviewRestartInstrumentedTest#${method}`, `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]);
const cleanupPrepared = cleanup('prepare');
assertPassed(cleanupPrepared, 'prepare');
let killed = '';
try { killed = cleanup('killDuringCleanup'); } catch (error) { killed = String(error.stdout || '') + String(error.stderr || ''); }
assertKilled(killed, 'killDuringCleanup');
if (!run(['get-state']).includes('device')) throw new Error('Emulator unavailable after cleanup interruption');
const cleaned = cleanup('recoverAfterCleanupKill');
assertPassed(cleaned, 'recoverAfterCleanupKill');
console.log('interrupted cleanup: resumed safely');
const batchId = randomBytes(16).toString('hex');
const batch = method => run(['shell', 'am', 'instrument', '-w', '-r', '-e', 'pmeReviewRestartId', batchId,
  '-e', 'class', `${pkg}.DraftReviewRestartInstrumentedTest#${method}`, `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]);
for (const method of ['prepare', 'confirmBatch', 'verifyConfirmedBatchAfterRestart']) {
  if (method === 'verifyConfirmedBatchAfterRestart') run(['shell', 'am', 'force-stop', pkg]);
  const result = batch(method);
  assertPassed(result, method);
}
console.log('confirmed batch: survived restart');
for (const afterCommit of [false, true]) {
  const currentId = randomBytes(16).toString('hex');
  const invoke = method => run(['shell', 'am', 'instrument', '-w', '-r', '-e', 'pmeReviewRestartId', currentId,
    '-e', 'pmeAfterCommit', String(afterCommit), '-e', 'class', `${pkg}.DraftReviewRestartInstrumentedTest#${method}`,
    `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]);
  for (const method of ['prepare', 'confirmBatch']) {
    const result = invoke(method);
    assertPassed(result, method);
  }
  const killMethod = afterCommit ? 'killAfterBatchCommitBeforeOutcome' : 'killDuringBatchWrite';
  let result = '';
  try { result = invoke(killMethod); } catch (error) { result = String(error.stdout || '') + String(error.stderr || ''); }
  assertKilled(result, killMethod);
  if (!run(['get-state']).includes('device')) throw new Error('Emulator unavailable after batch interruption');
  const restored = invoke('recoverBatchAfterKill');
  assertPassed(restored, 'recoverBatchAfterKill');
  console.log(afterCommit ? 'committed batch outcome reconstructed after process death' : 'interrupted batch write restored after process death');
}
const committedCleanupId = randomBytes(16).toString('hex');
const committedCleanup = method => run(['shell', 'am', 'instrument', '-w', '-r', '-e', 'pmeReviewRestartId', committedCleanupId,
  '-e', 'class', `${pkg}.DraftReviewRestartInstrumentedTest#${method}`, `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]);
const committedPrepared = committedCleanup('prepare');
assertPassed(committedPrepared, 'prepare');
let committedKilled = '';
try { committedKilled = committedCleanup('killDuringCommittedCleanup'); } catch (error) { committedKilled = String(error.stdout || '') + String(error.stderr || ''); }
assertKilled(committedKilled, 'killDuringCommittedCleanup');
if (!run(['get-state']).includes('device')) throw new Error('Emulator unavailable after committed cleanup interruption');
const committedRecovered = committedCleanup('recoverAfterCommittedCleanupKill');
assertPassed(committedRecovered, 'recoverAfterCommittedCleanupKill');
console.log('interrupted committed-backup cleanup: resumed safely');