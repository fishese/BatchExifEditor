// Injects journal write failures in the test-only app's synthetic fixture.
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
if (!adb || !serial) throw new Error('Specify emulator adb and serial');
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString();
for (const phase of ['prepared', 'moving-original', 'installing', 'installed']) {
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  const token = randomUUID();
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'recovery', `simulate-full-${phase}`, '--es', 'testToken', token]);
  let status = '';
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 100));
    const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']);
    if (value.startsWith(`${token}:`)) { status = value.slice(token.length + 1); break; }
  }
  console.log(`${phase}: ${status || 'timeout'}`);
  if (status !== 'fullRecovery=true') throw new Error(`Simulated no-space recovery failed at ${phase}`);
}
