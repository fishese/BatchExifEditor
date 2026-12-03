import { execFileSync } from 'node:child_process';
import { readFile } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
if (!adb || !serial) throw new Error('Missing emulator configuration');
const cases = [['test/fixtures/synthetic-baseline.jpg', 'header checked'], ['.tools/synthetic-dual-xmp.jpg', 'needs review']];
const pkg = 'cc.fishese.pme.spike';
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 });
for (const [index, [file, expected]] of cases.entries()) {
  run(['push', file, '/data/local/tmp/pme-layout-input.jpg']);
  try { run(['shell', 'run-as', pkg, 'cp', '/data/local/tmp/pme-layout-input.jpg', 'files/input.jpg']); }
  finally { run(['shell', 'rm', '-f', '/data/local/tmp/pme-layout-input.jpg']); }
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  const token = randomUUID();
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ez', 'xmpLayout', 'true', '--es', 'testToken', token]);
  let value = '';
  for (let i = 0; i < 100; i++) {
    await new Promise(resolve => setTimeout(resolve, 150));
    const result = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString();
    if (result.startsWith(`${token}:`)) { value = result.slice(token.length + 1); break; }
  }
  const copy = run(['exec-out', 'run-as', pkg, 'cat', 'files/input.jpg']);
  const ok = value === `xmpLayout=${expected}` && copy.equals(await readFile(file));
  console.log(`Synthetic XMP layout case ${index + 1}: ${ok ? 'passed' : `failed (${value})`}`);
  if (!ok) process.exitCode = 1;
}
