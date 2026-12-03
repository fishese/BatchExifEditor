import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env, pkg = 'cc.fishese.pme.spike';
if (!adb || !serial) throw new Error('Missing emulator configuration');
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString();
const token = randomUUID();
run(['shell', 'am', 'force-stop', pkg]);
run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ez', 'timezone', 'true', '--es', 'testToken', token]);
let result = '';
for (let i = 0; i < 100; i++) {
  await new Promise(resolve => setTimeout(resolve, 150));
  const text = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']);
  if (text.startsWith(`${token}:`)) { result = text.slice(token.length + 1); break; }
}
console.log(result || 'timezone test timed out');
if (result !== 'timezone=true') process.exitCode = 1;
