// Exercises a private test fixture made from copies supplied as arguments.
import { execFileSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { putPrivateFixture } from './adb-private-fixture.js';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
const [source, edited] = process.argv.slice(2);
if (!adb || !serial || !source || !edited) throw new Error('Specify emulator and two test JPEG copies');
const digest = data => createHash('sha256').update(data).digest('hex');
const originalBytes = await readFile(source), editedBytes = await readFile(edited);
const originalHash = digest(originalBytes), editedHash = digest(editedBytes);
const [before, after] = await Promise.all([fingerprint(source), fingerprint(edited)]);
if (originalHash === editedHash || before.sha256 !== after.sha256 || before.trailerLength !== after.trailerLength || before.trailerSha256 !== after.trailerSha256) throw new Error('Invalid staged test pair');
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 });
run(['shell', 'run-as', pkg, 'mkdir', '-p', 'files']);
for (const [bytes, name] of [[originalBytes, 'input.jpg'], [editedBytes, 'edited.jpg']]) {
  putPrivateFixture(adb, serial, pkg, name, bytes);
}
const fixture = 'files/photo-recovery-fixture';
for (const phase of ['prepared', 'held', 'installed', 'unexpected', 'collision', 'recover-candidate', 'recover-restored', 'recovered-repeat']) {
  const preparePhase = ['unexpected', 'collision', 'recover-candidate', 'recover-restored', 'recovered-repeat'].includes(phase) ? 'installed' : phase;
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', ...['original.jpg', 'stage.jpg', 'hold.jpg', 'candidate.jpg', 'journal.json', 'journal.json.bak', 'journal.json.new', 'death-pid.txt'].map(name => `${fixture}/${name}`), 'files/result.txt']);
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'photoRecovery', `prepare-${preparePhase}`]);
  const expected = { prepared: 'prepared', held: 'moving-original', installed: 'installing' }[preparePhase];
  let died = false;
  for (let i = 0; i < 150; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    let state, pid;
    try { state = run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/journal.json`]).toString(); pid = run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/death-pid.txt`]).toString().trim(); }
    catch { continue; }
    let data; try { data = JSON.parse(state); } catch { continue; }
    if (data.state !== expected || data.baseline !== originalHash || data.replacement !== editedHash || !Number.isSafeInteger(data.baselineMtime) || data.baselineMtime <= 0 || !Number.isSafeInteger(data.replacementMtime) || data.replacementMtime <= 0 || !/^\d+$/.test(pid)) continue;
    try { if (!run(['shell', 'pidof', pkg]).toString().trim().split(/\s+/).includes(pid)) { died = true; break; } }
    catch { died = true; break; }
  }
  if (!died) throw new Error(`Process death not observed at ${phase}`);
  run(['shell', 'am', 'force-stop', pkg]);
  if (phase === 'recover-candidate' || phase === 'recover-restored') {
    run(['shell', 'run-as', pkg, 'rm', '-f', `${fixture}/death-pid.txt`, 'files/result.txt']);
    run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'photoRecovery', `recover-crash-${phase === 'recover-candidate' ? 'candidate' : 'restored'}`]);
    let interrupted = false;
    for (let i = 0; i < 150; i++) {
      await new Promise(resolve => setTimeout(resolve, 100));
      let pid; try { pid = run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/death-pid.txt`]).toString().trim(); } catch { continue; }
      if (!/^\d+$/.test(pid)) continue;
      try { if (!run(['shell', 'pidof', pkg]).toString().trim().split(/\s+/).includes(pid)) { interrupted = true; break; } }
      catch { interrupted = true; break; }
    }
    if (!interrupted) throw new Error(`Recovery interruption not observed at ${phase}`);
    // The activity manager may recreate the killed test activity; stop it
    // before inspecting the exact interrupted state or starting recovery.
    run(['shell', 'am', 'force-stop', pkg]);
    const candidate = run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/candidate.jpg`]);
    if (digest(candidate) !== editedHash) throw new Error('Interrupted recovery lost its replacement candidate');
    const protectedFile = phase === 'recover-candidate' ? 'hold.jpg' : 'original.jpg';
    if (digest(run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/${protectedFile}`])) !== originalHash) throw new Error('Interrupted recovery lost its protected original');
  }
  if (phase === 'unexpected') run(['shell', 'run-as', pkg, 'cp', 'files/input.jpg', `${fixture}/original.jpg`]);
  if (phase === 'collision') run(['shell', 'run-as', pkg, 'cp', 'files/input.jpg', `${fixture}/candidate.jpg`]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  const token = randomUUID();
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'photoRecovery', 'recover', '--es', 'testToken', token]);
  let status = '';
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 150));
    let value; try { value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString(); } catch { continue; }
    if (value.startsWith(`${token}:`)) { status = value.slice(token.length + 1); break; }
  }
  const restored = run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/original.jpg`]);
  if (phase === 'unexpected' || phase === 'collision') {
    const hold = run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/hold.jpg`]);
    const candidate = phase === 'collision' ? run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/candidate.jpg`]) : null;
    const expectedError = phase === 'unexpected' ? 'Unexpected replacement requires review' : 'Fixture rename conflict';
    if (!status.includes(expectedError) || digest(hold) !== originalHash || digest(restored) !== (phase === 'unexpected' ? originalHash : editedHash) || (candidate && digest(candidate) !== originalHash)) throw new Error(`Conflict was not protected at ${phase}: ${status}`);
    console.log(`Private photo-copy ${phase} conflict: safely rejected`);
    continue;
  }
  const candidate = ['installed', 'recover-candidate', 'recover-restored', 'recovered-repeat'].includes(phase) ? run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/candidate.jpg`]) : null;
  if (status !== 'photoRecovery=true' || digest(restored) !== originalHash || (candidate && digest(candidate) !== editedHash)) throw new Error(`Recovery failed at ${phase}: ${status}`);
  if (phase === 'recovered-repeat') {
    run(['shell', 'am', 'force-stop', pkg]); run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
    const repeatToken = randomUUID();
    run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'photoRecovery', 'recover', '--es', 'testToken', repeatToken]);
    let repeat = '';
    for (let i = 0; i < 100; i++) {
      await new Promise(resolve => setTimeout(resolve, 150));
      try { const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString(); if (value.startsWith(`${repeatToken}:`)) { repeat = value.slice(repeatToken.length + 1); break; } } catch {}
    }
    if (repeat !== 'photoRecovery=true' || digest(run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/original.jpg`])) !== originalHash || digest(run(['exec-out', 'run-as', pkg, 'cat', `${fixture}/candidate.jpg`])) !== editedHash) throw new Error('Repeated recovery changed protected data');
  }
  console.log(`Private photo-copy recovery at ${phase}: passed`);
}
if (digest(await readFile(source)) !== originalHash || digest(await readFile(edited)) !== editedHash) throw new Error('Local test inputs changed');
