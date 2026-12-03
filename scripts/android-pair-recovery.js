import { execFileSync } from 'node:child_process';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
if (!adb || !serial) throw new Error('Specify emulator adb and serial');
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString();
run(['shell', 'am', 'force-stop', pkg]);
run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`]);
for (let i = 0; i < 100; i++) {
  await new Promise(resolve => setTimeout(resolve, 100));
  if (run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).trim() === 'idle') break;
}
async function untilDead() {
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    try { if (!run(['shell', 'pidof', pkg]).trim()) return; } catch { return; }
  }
  throw new Error('Test process did not terminate');
}
for (const phase of ['prepared', 'jpeg', 'raw']) {
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'pairRecovery', `prepare-${phase}`]);
  const expected = { prepared: 'prepared', jpeg: 'moving-jpeg', raw: 'moving-raw' }[phase];
  let journal = '';
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    journal = run(['exec-out', 'run-as', pkg, 'cat', 'files/pair-fixture/pair.json']);
    if (journal.includes(`"${expected}"`)) break;
  }
  if (!journal.includes(`"${expected}"`)) throw new Error(`Missing ${phase} journal`);
  await untilDead();
  if (phase === 'raw') {
    run(['shell', 'am', 'force-stop', pkg]);
    run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'pairRecovery', 'recover-crash']);
    // The app may restart automatically, so compare the recorded killed PID.
    let killedPid = '';
    for (let i = 0; i < 100; i++) {
      await new Promise(resolve => setTimeout(resolve, 100));
      const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/pair-fixture/recovery-crash.pid']).trim();
      if (/^\d+$/.test(value)) { killedPid = value; break; }
    }
    if (!killedPid) throw new Error('Interrupted recovery did not start');
    let ended = false;
    for (let i = 0; i < 100; i++) {
      await new Promise(resolve => setTimeout(resolve, 100));
      try { if (!run(['shell', 'pidof', pkg]).trim().split(/\s+/).includes(killedPid)) { ended = true; break; } } catch { ended = true; break; }
    }
    if (!ended) throw new Error('Recovery process did not terminate');
  }
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'pairRecovery', 'recover']);
  let result = '';
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']);
    if (value.startsWith('pairRecovery=') || value.startsWith('error:')) { result = value; break; }
  }
  console.log(`${phase}: ${result || 'timeout'}`);
  if (result !== 'pairRecovery=true') throw new Error(`Pair recovery failed at ${phase}`);
}
