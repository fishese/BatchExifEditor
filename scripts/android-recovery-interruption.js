// Only synthetic app-private recovery fixtures are used.
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
if (!adb || !serial) throw new Error('Specify emulator adb and serial');
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString();
function content(name) {
  // adb exec-out can report a missing file in its output while returning zero.
  try { const value = run(['exec-out', 'run-as', pkg, 'cat', `files/recovery-fixture/${name}.bin`]); return ['synthetic original', 'synthetic replacement'].includes(value) ? value : null; }
  catch { return null; }
}
async function waitForDeath(expected) {
  for (let i = 0; i < 150; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    if (!expected()) continue;
    let terminatedPid;
    try { terminatedPid = run(['exec-out', 'run-as', pkg, 'cat', 'files/recovery-fixture/death-pid.txt']).trim(); } catch { continue; }
    if (!/^\d+$/.test(terminatedPid)) continue;
    try { if (!run(['shell', 'pidof', pkg]).trim().split(/\s+/).includes(terminatedPid)) return; } catch { return; }
  }
  throw new Error('Expected test process to terminate');
}
for (const phase of ['displaced', 'restored']) {
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  run(['shell', 'run-as', pkg, 'rm', '-f', ...['original.bin', 'stage.bin', 'hold.bin', 'candidate.bin', 'journal.json', 'journal.json.bak', 'journal.json.new', 'death-pid.txt'].map(name => `files/recovery-fixture/${name}`)]);
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'recovery', 'prepare-installed']);
  await waitForDeath(() => content('original') === 'synthetic replacement' && content('hold') === 'synthetic original');
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/recovery-fixture/death-pid.txt']);
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'recovery', `recover-crash-${phase}`]);
  await waitForDeath(() => content('candidate') === 'synthetic replacement' && (phase === 'displaced' ? content('original') === null && content('hold') === 'synthetic original' : content('original') === 'synthetic original' && content('hold') === null));
  run(['shell', 'am', 'force-stop', pkg]);
  const token = randomUUID();
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'recovery', 'recover', '--es', 'testToken', token]);
  let status = '';
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']);
    if (value.startsWith(`${token}:`)) { status = value.slice(token.length + 1); break; }
  }
  console.log(`${phase}: ${status || 'timeout'}`);
  if (status !== 'recovery=true') throw new Error(`Recovery restart failed at ${phase}`);
}
