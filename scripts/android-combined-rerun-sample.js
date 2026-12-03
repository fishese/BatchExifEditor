// Rerun and redo explicit, previously staged test copies only.
import { execFileSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { auditMetadata } from '../src/metadata-audit.js';
import { correctCameraTime } from '../src/time-and-assignment.js';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, EXIFTOOL: exiftool } = process.env;
const samples = process.argv.slice(2);
if (!adb || !serial || !exiftool || !samples.length) throw new Error('Select an emulator, ExifTool and staged copies');
const pkg = 'cc.fishese.photometadataeditor', dir = '.tools/combined-rerun-audit';
const run = args => execFileSync(adb, ['-s', serial, ...args], { maxBuffer: 32_000_000 });
const tool = args => execFileSync(exiftool, ['-config', 'android-spike/app/src/main/assets/pme-exiftool.config', ...args], { maxBuffer: 64_000_000 });
const inventory = file => JSON.parse(tool(['-json', '-n', '-a', '-G1', '-s', '-u', '-ee', '-api', 'RequestAll=3', file]))[0];
const digest = data => createHash('sha256').update(data).digest('hex');
const nextJob = 'cccccccccccccccccccccccccccccccc';
await mkdir(dir, { recursive: true });

async function prepare(sample, seconds) {
  const id = randomBytes(16).toString('hex'), remote = `/data/local/tmp/pme-combined-${id}.jpg`;
  const input = `cache/pme-combined-input-${id}.jpg`, output = `cache/pme-combined-output-${id}.jpg`, status = `cache/pme-combined-status-${id}.txt`;
  try {
    run(['push', sample, remote]); run(['shell', 'run-as', pkg, 'cp', remote, input]); run(['shell', 'rm', '-f', remote]);
    const test = run(['shell', 'am', 'instrument', '-w', '-e', 'pmeCombinedSampleId', id,
      '-e', 'pmeCombinedCameraError', String(seconds), '-e', 'pmeCombinedJobId', nextJob,
      '-e', 'class', `${pkg}.DescriptionStagePreparationInstrumentedTest#checksExplicitSampleCopyWithCombinedDraft`,
      `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]).toString();
    if (!test.includes('OK (1 test)')) throw new Error('Rerun instrumentation failed');
    const outcome = run(['exec-out', 'run-as', pkg, 'cat', status]).toString().trim();
    if (outcome !== 'unchanged' && !outcome.startsWith('passed')) return { outcome };
    return { outcome, bytes: run(['exec-out', 'run-as', pkg, 'cat', output]) };
  } finally {
    try { run(['shell', 'rm', '-f', remote]); } catch {}
    try { run(['shell', 'run-as', pkg, 'rm', '-f', input, output, status]); } catch {}
  }
}

let failures = 0;
for (const [index, sample] of samples.entries()) {
  const id = randomBytes(16).toString('hex'), output = `${dir}/${id}-redo.jpg`;
  try {
    const beforeBytes = await readFile(sample);
    const repeat = await prepare(sample, 10);
    if (repeat.outcome !== 'unchanged' || !repeat.bytes || digest(repeat.bytes) !== digest(beforeBytes)) throw new Error(`Repeat requires review: ${repeat.outcome}`);
    const redo = await prepare(sample, 20);
    if (!redo.outcome.startsWith('passed') || !redo.bytes) throw new Error(`Redo requires review: ${redo.outcome}`);
    await writeFile(output, redo.bytes);
    const before = inventory(sample), after = inventory(output);
    const baseline = before['XMP-pme:OriginalCaptureTime'];
    const wall = typeof baseline === 'string' ? baseline.replace(/^(\d{4}):(\d{2}):(\d{2}) /, '$1-$2-$3T') : '';
    const corrected = correctCameraTime(wall, 20).slice(0, 19).replace(/^(\d{4})-(\d{2})-(\d{2})T/, '$1:$2:$3 ');
    const oldImage = await fingerprint(sample), newImage = await fingerprint(output);
    const audit = auditMetadata(before, after, { captureTime: true, description: true });
    const allowed = new Set(['ExifIFD:AmbientTemperature', 'ExifIFD:Pressure', 'ExifIFD:WaterDepth', 'ExifIFD:Acceleration', 'IFD0:Rating', 'InteropIFD:InteropVersion']);
    const unexpected = audit.unexpected.filter(item => !(item.change === 'removed' && allowed.has(item.key)));
    const checks = {
      corrected: after['ExifIFD:DateTimeOriginal'] === corrected,
      baseline: after['XMP-pme:OriginalCaptureTime'] === baseline,
      initialJob: after['XMP-pme:InitialJobId'] === before['XMP-pme:InitialJobId'],
      latestJob: after['XMP-pme:LastAppliedJobId'] === nextJob,
      image: oldImage.sha256 === newImage.sha256 && oldImage.trailerSha256 === newImage.trailerSha256,
      metadata: unexpected.length === 0,
      input: digest(await readFile(sample)) === digest(beforeBytes),
    };
    if (process.env.PME_REQUIRE_OPTIONAL_EXIF_PRESERVATION === '1') {
      checks.optionalFields = [...allowed].every(key => !Object.hasOwn(before, key) || Object.hasOwn(after, key) && before[key] === after[key]);
    }
    await writeFile(`${dir}/${id}-local-report.json`, JSON.stringify({ checks, audit }, null, 2));
    if (Object.values(checks).some(value => !value)) throw new Error('Independent redo checks failed');
    console.log(`Sample ${index + 1}: repeat and redo passed`);
  } catch (error) {
    failures++; await writeFile(`${dir}/${id}-error.txt`, String(error.stack || error));
    console.log(`Sample ${index + 1}: requires review`);
  }
}
if (failures) process.exitCode = 1;
