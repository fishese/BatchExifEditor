// Runs only the synthetic app-private backup fixture in the test-only app.
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
if (!adb || !serial) throw new Error('Specify emulator adb and serial');
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString();
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
const read = path => { try { return run(['exec-out', 'run-as', pkg, 'cat', path]).trim(); } catch { return ''; } };
const start = (action, token) => run(['shell', 'am', 'start', ...(action.startsWith('crash-') ? [] : ['-W']), '-f', '0x10008000', '-n', `${pkg}/.SpikeActivity`, '--es', 'verifiedBackup', action, '--es', 'testToken', token]);

async function result(action) {
  // An emulator can restore the prior activity immediately after an APK update.
  // Retry one launch only when no result for our token was returned.
  for (let attempt = 0; attempt < 2; attempt++) {
    run(['shell', 'am', 'force-stop', pkg]);
    const token = randomUUID(); start(action, token);
    for (let i = 0; i < 150; i++) {
      await pause(100);
      const value = read('files/result.txt');
      if (value.startsWith(`${token}:`)) return value.slice(token.length + 1);
    }
  }
  throw new Error(`Timed out waiting for ${action}`);
}

const basic = await result('exercise');
console.log(`copy, corruption and collision cases: ${basic}`);
if (basic !== 'verifiedBackup=true') throw new Error('Synthetic backup checks failed');

for (const phase of ['partial', 'published', 'manifest']) {
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/verified-backup-fixture/death-pid.txt']);
  start(`crash-${phase}`, randomUUID());
  let died = false;
  for (let i = 0; i < 150; i++) {
    await pause(100);
    const pid = read('files/verified-backup-fixture/death-pid.txt');
    if (!/^\d+$/.test(pid)) continue;
    let current = '';
    try { current = run(['shell', 'pidof', pkg]); } catch {}
    if (!current.trim().split(/\s+/).includes(pid)) { died = true; break; }
  }
  if (!died) throw new Error(`Expected process death at ${phase}`);
  const status = await result('inspect');
  const expected = `backupVerified=${phase === 'manifest'} sourceIntact=true`;
  console.log(`${phase} interruption: ${status}`);
  if (status !== expected) throw new Error(`Unexpected state after ${phase}`);
  const retry = await result('retry');
  console.log(`${phase} retry: ${retry}`);
  if (retry !== 'retryBlocked=true') throw new Error(`Retry overwrote evidence after ${phase}`);
}
