import { execFileSync } from 'node:child_process';
import { readFile } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
if (!adb || !serial) throw new Error('Missing emulator configuration');
const cases = [[1, '256x128:RGBY'], [2, '256x128:GRYB'], [3, '256x128:YBGR'], [4, '256x128:BYRG'], [5, '128x256:RBGY'], [6, '128x256:BRYG'], [7, '128x256:YGBR'], [8, '128x256:GYRB']];
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 });
for (const [orientation, expected] of cases) {
  const file = `.tools/pme-orientation-${orientation}.jpg`;
  run(['push', file, '/data/local/tmp/pme-thumb-input.jpg']);
  try { run(['shell', 'run-as', pkg, 'cp', '/data/local/tmp/pme-thumb-input.jpg', 'files/input.jpg']); }
  finally { run(['shell', 'rm', '-f', '/data/local/tmp/pme-thumb-input.jpg']); }
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  const token = randomUUID();
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ez', 'thumbnailFallback', 'true', '--es', 'testToken', token]);
  let value = '';
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 150));
    const result = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString();
    if (result.startsWith(`${token}:`)) { value = result.slice(token.length + 1); break; }
  }
  const copy = run(['exec-out', 'run-as', pkg, 'cat', 'files/input.jpg']);
  const ok = value === `thumbnail=${expected}` && copy.equals(await readFile(file));
  console.log(`Synthetic thumbnail orientation ${orientation}: ${ok ? 'passed' : `failed (${value})`}`);
  if (!ok) process.exitCode = 1;
}
