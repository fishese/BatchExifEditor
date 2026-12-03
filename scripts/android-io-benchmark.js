// App-private staging of a caller-provided test copy. No media is modified.
import { execFileSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
const file = process.argv[2];
if (!adb || !serial || !file) throw new Error('Specify emulator adb, serial and a test JPEG');
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 });
const hash = value => createHash('sha256').update(value).digest('hex');
const before = hash(await readFile(file));
run(['push', file, '/data/local/tmp/pme-io-input.jpg']);
try { run(['shell', 'run-as', pkg, 'cp', '/data/local/tmp/pme-io-input.jpg', 'files/input.jpg']); }
finally { run(['shell', 'rm', '-f', '/data/local/tmp/pme-io-input.jpg']); }
run(['shell', 'am', 'force-stop', pkg]);
run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
const token = randomUUID();
run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ei', 'ioRuns', '100', '--es', 'testToken', token]);
let status = '';
for (let i = 0; i < 360; i++) {
  await new Promise(resolve => setTimeout(resolve, 500));
  const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString();
  if (value.startsWith(`${token}:`)) { status = value.slice(token.length + 1); break; }
}
if (!status.startsWith('ioBenchmark=true ') || hash(await readFile(file)) !== before || hash(run(['exec-out', 'run-as', pkg, 'cat', 'files/input.jpg'])) !== before) throw new Error(`Staging benchmark failed: ${status || 'timeout'}`);
console.log(status);
