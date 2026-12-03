// Exercises only a small synthetic fixture in the test app's private cache.
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
if (!adb || !serial) throw new Error('Specify adb and an explicit test device');
const pkg = 'cc.fishese.photometadataeditor', id = randomBytes(16).toString('hex');
function run(args) { return execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString(); }
for (const method of ['prepare', 'inspectAfterRestart']) {
  if (method === 'inspectAfterRestart') run(['shell', 'am', 'force-stop', pkg]);
  const output = run(['shell', 'am', 'instrument', '-w', '-e', 'pmeRestartId', id, '-e', 'class', `cc.fishese.photometadataeditor.CheckpointRestartInstrumentedTest#${method}`, `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]);
  if (!output.includes('OK (1 test)')) throw new Error(`${method} failed: ${output}`);
  console.log(`${method}: passed`);
}
for (const [method, phase] of [['crashDuringCopy', 'copy'], ['crashAfterCopy', 'after-copy']]) {
  const crashId = randomBytes(16).toString('hex');
  run(['shell', 'am', 'force-stop', pkg]);
  let output = '';
  try { output = run(['shell', 'am', 'instrument', '-w', '-e', 'pmeRestartId', crashId, '-e', 'class', `cc.fishese.photometadataeditor.CheckpointRestartInstrumentedTest#${method}`, `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]); }
  catch (error) { output = String(error.stdout || '') + String(error.stderr || ''); }
  if (output.includes('OK (1 test)')) throw new Error(`Expected process death in ${method}`);
  const inspection = run(['shell', 'am', 'instrument', '-w', '-e', 'pmeRestartId', crashId, '-e', 'pmeCrashPhase', phase, '-e', 'class', 'cc.fishese.photometadataeditor.CheckpointRestartInstrumentedTest#inspectInterrupted', `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]);
  if (!inspection.includes('OK (1 test)')) throw new Error(`${method} recovery failed: ${inspection}`);
  console.log(`${method}: incomplete preparation retained without checkpoint`);
}
