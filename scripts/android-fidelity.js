// Explicitly selected JPEGs only; adb serial and executable must be supplied.
import { execFileSync } from 'node:child_process';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { putPrivateFixture } from './adb-private-fixture.js';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
const args = process.argv.slice(2);
const expectedArg = args.find(value => value.startsWith('--expect-rejection='));
const expectedRejection = expectedArg?.slice('--expect-rejection='.length) || '';
const samples = args.filter(value => !value.startsWith('--expect-rejection='));
if (!adb || !serial || !samples.length) throw new Error('Specify ANDROID_ADB, ANDROID_SERIAL and JPEG paths');
const run = (args, opts = {}) => execFileSync(adb, ['-s', serial, ...args], { maxBuffer: 100_000_000, stdio: ['ignore', 'pipe', 'pipe'], ...opts });
const pkg = 'cc.fishese.pme.spike';
const dir = '.tools/android-fidelity';
await mkdir(dir, { recursive: true });
const results = [];
for (let i = 0; i < samples.length; i++) {
  const sample = samples[i];
  try {
    putPrivateFixture(adb, serial, pkg, 'input.jpg', await readFile(sample));
    run(['shell', 'am', 'force-stop', pkg]);
    run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
    run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ez', 'androidx', 'true']);
    let status = '';
    for (let attempt = 0; attempt < 100; attempt++) {
      await new Promise(resolve => setTimeout(resolve, 200));
      try { const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString(); if (value.startsWith('noOp=') || value.startsWith('error:')) { status = value; break; } } catch {}
    }
    if (!status) throw new Error('Test timed out');
    if (!status.startsWith('noOp=')) {
      if (expectedRejection && status.includes(expectedRejection)) {
        const input = run(['exec-out', 'run-as', pkg, 'cat', 'files/input.jpg']);
        const staged = run(['exec-out', 'run-as', pkg, 'cat', 'files/first.jpg']);
        results.push({ status: 'expected rejection', unchanged: input[0] === 255 && input.equals(staged) });
      } else results.push({ status });
      continue;
    }
    for (const name of ['input', 'first', 'repeat', 'redo']) {
      const bytes = run(['exec-out', 'run-as', pkg, 'cat', `files/${name}.jpg`]);
      if (bytes[0] !== 0xff || bytes[1] !== 0xd8) throw new Error('Invalid retrieved JPEG');
      await writeFile(`${dir}/${i}-${name}.jpg`, bytes);
    }
    const [before, first, redo] = await Promise.all(['input', 'first', 'redo'].map(n => fingerprint(`${dir}/${i}-${n}.jpg`)));
    results.push({ status, imagePreserved: [first, redo].every(x => x.sha256 === before.sha256), trailerPreserved: [first, redo].every(x => x.trailerLength === before.trailerLength && x.trailerSha256 === before.trailerSha256) });
  } catch (error) { results.push({ status: 'test failed', error: error.message.split('\n')[0] }); }
}
await writeFile(`${dir}/results.json`, JSON.stringify(results, null, 2));
console.log(JSON.stringify(results, null, 2));
if (results.some(x => expectedRejection ? x.status !== 'expected rejection' || !x.unchanged : x.status !== 'noOp=true redo=true' || !x.imagePreserved || !x.trailerPreserved)) process.exitCode = 1;
