// Only the test-only app's synthetic recovery fixture is touched.
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
if (!adb || !serial) throw new Error('Specify emulator adb and serial');
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString();
for (const phase of ['prepared', 'held', 'installed']) {
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt', ...['original.bin', 'stage.bin', 'hold.bin', 'candidate.bin', 'journal.json', 'journal.json.bak', 'journal.json.new', 'death-pid.txt'].map(name => `files/recovery-fixture/${name}`)]);
  run(['shell', 'am', 'start', '-f', '0x10008000', '-n', `${pkg}/.SpikeActivity`, '--es', 'recovery', `prepare-${phase}`]);
  let died = false, journal = '';
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    let killedPid;
    try { journal = run(['exec-out', 'run-as', pkg, 'cat', 'files/recovery-fixture/journal.json']); killedPid = run(['exec-out', 'run-as', pkg, 'cat', 'files/recovery-fixture/death-pid.txt']).trim(); } catch { continue; }
    const expected = { prepared: 'prepared', held: 'moving-original', installed: 'installing' }[phase];
    if (!journal.includes(`"${expected}"`) || !/^\d+$/.test(killedPid)) continue;
    try { if (!run(['shell', 'pidof', pkg]).trim().split(/\s+/).includes(killedPid)) { died = true; break; } } catch { died = true; break; }
  }
  if (!died) throw new Error(`Process did not terminate at ${phase}`);
  if (!journal.includes('state')) throw new Error(`Journal missing at ${phase}`);
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  const token = randomUUID();
  run(['shell', 'am', 'start', '-f', '0x10008000', '-n', `${pkg}/.SpikeActivity`, '--es', 'recovery', 'recover', '--es', 'testToken', token]);
  let status = '';
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']);
    if (value.startsWith(`${token}:`)) { status = value.slice(token.length + 1); break; }
  }
  console.log(`${phase}: ${status || 'timeout'}`);
  if (status !== 'recovery=true') throw new Error(`Recovery failed at ${phase}`);
}
