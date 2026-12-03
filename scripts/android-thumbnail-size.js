import { execFileSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { readFile } from 'node:fs/promises';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
const file = process.argv[2];
if (!adb || !serial || !file) throw new Error('Missing emulator configuration or test JPEG');
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 });
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const before = sha(await readFile(file));
run(['push', file, '/data/local/tmp/pme-thumb-size.jpg']);
try { run(['shell', 'run-as', pkg, 'cp', '/data/local/tmp/pme-thumb-size.jpg', 'files/input.jpg']); }
finally { run(['shell', 'rm', '-f', '/data/local/tmp/pme-thumb-size.jpg']); }
run(['shell', 'am', 'force-stop', pkg]);
run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
const token = randomUUID();
run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ez', 'thumbnailSize', 'true', '--es', 'testToken', token]);
let value = '';
for (let i = 0; i < 100; i++) {
  await new Promise(resolve => setTimeout(resolve, 150));
  const result = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString();
  if (result.startsWith(`${token}:`)) { value = result.slice(token.length + 1); break; }
}
const dimensions = /^thumbnailSize=(\d+)x(\d+)$/.exec(value);
const unchanged = sha(await readFile(file)) === before && sha(run(['exec-out', 'run-as', pkg, 'cat', 'files/input.jpg'])) === before;
if (!dimensions || Number(dimensions[1]) > 320 || Number(dimensions[2]) > 320 || !unchanged) throw new Error(`Thumbnail test failed: ${value || 'timeout'}`);
console.log('Full-size sample produced a bounded thumbnail; input unchanged.');
