import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env, file = process.argv[2], pkg = 'cc.fishese.pme.spike';
if (!adb || !serial || !file) throw new Error('Provide emulator and one explicit sample');
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'] }).toString();
run(['push', file, '/data/local/tmp/pme-benchmark-input.jpg']);
try { run(['shell', 'run-as', pkg, 'cp', '/data/local/tmp/pme-benchmark-input.jpg', 'files/input.jpg']); }
finally { run(['shell', 'rm', '-f', '/data/local/tmp/pme-benchmark-input.jpg']); }
run(['shell', 'am', 'force-stop', pkg]); run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
const token = randomUUID();
run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ei', 'hashRuns', '10', '--es', 'testToken', token]);
let result = '';
for (let i = 0; i < 300; i++) {
  await new Promise(resolve => setTimeout(resolve, 200));
  const text = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']);
  if (text.startsWith(`${token}:`)) { result = text.slice(token.length + 1); break; }
}
console.log(result || 'benchmark timed out');
if (!/^benchmark=\d+ runs=10 bytes=\d+$/.test(result)) process.exitCode = 1;
