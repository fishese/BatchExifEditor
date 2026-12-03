import { execFileSync } from 'node:child_process';
import { fingerprint } from '../src/jpeg-fingerprint.js';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial } = process.env;
const malformed = process.argv.includes('--malformed');
const samples = process.argv.slice(2).filter(value => value !== '--malformed'), pkg = 'cc.fishese.pme.spike';
if (!adb || !serial || !samples.length) throw new Error('Missing explicit test configuration');
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 }).toString();
for (let index = 0; index < samples.length; index++) {
  let expected;
  try { expected = await fingerprint(samples[index]); if (malformed) throw new Error('Desktop parser unexpectedly accepted the file'); }
  catch (error) { if (!malformed) throw error; }
  run(['push', samples[index], '/data/local/tmp/pme-hash-input.jpg']);
  try { run(['shell', 'run-as', pkg, 'cp', '/data/local/tmp/pme-hash-input.jpg', 'files/input.jpg']); }
  finally { run(['shell', 'rm', '-f', '/data/local/tmp/pme-hash-input.jpg']); }
  run(['shell', 'am', 'force-stop', pkg]);
  run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--ez', 'hash', 'true']);
  let value = '';
  for (let i = 0; i < 150; i++) {
    await new Promise(resolve => setTimeout(resolve, 200));
    const candidate = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']);
    if (candidate.startsWith('hash=') || candidate.startsWith('error:')) { value = candidate; break; }
  }
  const wanted = expected ? `hash=${expected.sha256} ${expected.trailerLength} ${expected.trailerSha256}` : '';
  const ok = malformed ? !expected && value.startsWith('error:') : value === wanted;
  console.log(`Fixture ${index + 1}: ${ok ? (malformed ? 'both parsers rejected it' : 'desktop and Android fingerprints match') : 'fingerprint failed or mismatched'}`);
  if (!ok) process.exitCode = 1;
}
