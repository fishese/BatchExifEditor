import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env, file = process.argv[2], pkg = 'cc.fishese.pme.spike';
if (!adb || !serial || !file) throw new Error('Missing emulator configuration');
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString();
run(['push', file, '/data/local/tmp/pme-cancel-input.jpg']);
try { run(['shell', 'run-as', pkg, 'cp', '/data/local/tmp/pme-cancel-input.jpg', 'files/input.jpg']); }
finally { run(['shell', 'rm', '-f', '/data/local/tmp/pme-cancel-input.jpg']); }
run(['shell', 'am', 'force-stop', pkg]); run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
const token = randomUUID();
run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ez', 'cancelHash', 'true', '--es', 'testToken', token]);
let result = '';
for (let i = 0; i < 100; i++) {
  await new Promise(resolve => setTimeout(resolve, 150));
  const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']);
  if (value.startsWith(`${token}:`)) { result = value.slice(token.length + 1); break; }
}
console.log(result || 'cancellation test timed out');
if (result !== 'cancelled=true') process.exitCode = 1;
