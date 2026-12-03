// Only creates uniquely named synthetic JPEGs in Internal storage/testexif.
// A failed recovery deliberately retains that fixture and its app-private backup.
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, PME_PHONE_TEST_FOLDER: folder } = process.env;
if (!adb || !serial || folder !== 'testexif') throw new Error('Select the authorized phone and explicitly set PME_PHONE_TEST_FOLDER=testexif');
const pkg = 'cc.fishese.photometadataeditor';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], timeout: 120000 }).toString();
for (const interruptRestore of [false, true]) {
  const id = randomBytes(16).toString('hex');
  const invoke = method => run(['shell', 'am', 'instrument', '-w', '-e', 'pmePhoneTest', 'true', '-e', 'pmeFixtureId', id,
    '-e', 'class', `${pkg}.PhoneProviderRestartInstrumentedTest#${method}`, `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]);
  console.log(`Synthetic fixture ${id}: preparing`);
  const prepared = invoke('prepare');
  if (!prepared.includes('OK (1 test)')) throw new Error(`Preparation failed for ${id}: ${prepared}`);
  for (const method of interruptRestore ? ['killDuringWrite', 'killDuringRestore'] : ['killDuringWrite']) {
    let result = '';
    try { result = invoke(method); } catch (error) { result = String(error.stdout || '') + String(error.stderr || ''); }
    if (result.includes('OK (1 test)')) throw new Error(`Expected process termination in ${method} for ${id}`);
    if (!run(['get-state']).includes('device')) throw new Error(`Phone unavailable; retain fixture and backup ${id}`);
  }
  const recovered = invoke('recoverAndRemove');
  if (!recovered.includes('OK (1 test)')) throw new Error(`Recovery failed; retain fixture and backup ${id}: ${recovered}`);
  console.log(interruptRestore ? 'Interrupted write and restore: original recovered' : 'Interrupted write: original recovered');
}
