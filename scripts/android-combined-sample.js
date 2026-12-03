// Explicitly supplied copies only. Detailed results remain in ignored local storage.
import { execFileSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { auditMetadata } from '../src/metadata-audit.js';
import { correctCameraTime } from '../src/time-and-assignment.js';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { jpegFrameDimensions } from '../src/jpeg-frame-dimensions.js';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, EXIFTOOL: exiftool } = process.env;
const samples = process.argv.slice(2);
if (!adb || !serial || !exiftool || !samples.length) throw new Error('Select an emulator, ExifTool and explicit sample copies');
const pkg = 'cc.fishese.photometadataeditor', dir = '.tools/combined-sample-audit';
const run = args => execFileSync(adb, ['-s', serial, ...args], { maxBuffer: 32_000_000 });
const tool = args => execFileSync(exiftool, ['-config', 'android-spike/app/src/main/assets/pme-exiftool.config', ...args], { maxBuffer: 64_000_000 });
const hash = data => createHash('sha256').update(data).digest('hex');
const inventory = file => JSON.parse(tool(['-json', '-n', '-a', '-G1', '-s', '-u', '-ee', '-api', 'RequestAll=3', file]))[0];
await mkdir(dir, { recursive: true });
let failed = 0;
for (const [index, sample] of samples.entries()) {
  const id = randomBytes(16).toString('hex'), remote = `/data/local/tmp/pme-combined-${id}.jpg`;
  const input = `cache/pme-combined-input-${id}.jpg`, output = `cache/pme-combined-output-${id}.jpg`, status = `cache/pme-combined-status-${id}.txt`;
  const resultPath = `${dir}/${id}-staged.jpg`;
  const source = await readFile(sample);
  if (source.length > 20_000_000) throw new Error('Sample exceeds test limit');
  try {
    run(['push', sample, remote]); run(['shell', 'run-as', pkg, 'cp', remote, input]); run(['shell', 'rm', '-f', remote]);
    const test = run(['shell', 'am', 'instrument', '-w', '-e', 'pmeCombinedSampleId', id, '-e', 'class',
      `${pkg}.DescriptionStagePreparationInstrumentedTest#checksExplicitSampleCopyWithCombinedDraft`,
      `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]).toString();
    if (!test.includes('OK (1 test)')) throw new Error('Sample instrumentation failed');
    const outcome = run(['exec-out', 'run-as', pkg, 'cat', status]).toString().trim();
    if (!outcome.startsWith('passed')) {
      await writeFile(`${dir}/${id}-local-rejection.txt`, outcome);
      console.log(`Sample ${index + 1}: requires review`);
      failed++; continue;
    }
    const staged = run(['exec-out', 'run-as', pkg, 'cat', output]);
    await writeFile(resultPath, staged);
    if (hash(await readFile(sample)) !== hash(source)) throw new Error('Input copy changed');
    const before = inventory(sample), after = inventory(resultPath), binary = {};
    for (const tag of ['MakerNotes', 'ThumbnailImage', 'PreviewImage', 'ICC_Profile']) {
      const a = tool(['-b', `-${tag}`, sample]), b = tool(['-b', `-${tag}`, resultPath]);
      binary[tag] = { extracted: a.length > 0, same: a.equals(b) };
    }
    const oldImage = await fingerprint(sample), newImage = await fingerprint(resultPath);
    const audit = auditMetadata(before, after, { captureTime: true, gpsMode: 'replace', description: true,
      addedFrameDimensions: jpegFrameDimensions(source), verifiedBinary: {
        ThumbnailImage: binary.ThumbnailImage.extracted && binary.ThumbnailImage.same,
        PreviewImage: binary.PreviewImage.extracted && binary.PreviewImage.same,
      } });
    const allowed = new Set(['ExifIFD:AmbientTemperature', 'ExifIFD:Pressure', 'ExifIFD:WaterDepth', 'ExifIFD:Acceleration', 'IFD0:Rating', 'InteropIFD:InteropVersion']);
    const unexpected = audit.unexpected.filter(item => !(item.change === 'removed' && allowed.has(item.key)));
    const start = before['ExifIFD:DateTimeOriginal'];
    const wall = typeof start === 'string' ? start.replace(/^(\d{4}):(\d{2}):(\d{2}) /, '$1-$2-$3T') : '';
    const corrected = correctCameraTime(wall, 10).slice(0, 19).replace(/^(\d{4})-(\d{2})-(\d{2})T/, '$1:$2:$3 ');
    const checks = {
      time: after['ExifIFD:DateTimeOriginal'] === corrected,
      offset: after['ExifIFD:OffsetTimeOriginal'] === '+08:00',
      description: after['XMP-dc:Description'] === '珊瑚 test',
      baseline: after['XMP-pme:OriginalCaptureTime'] === start,
      gps: Math.abs(Math.abs(after['GPS:GPSLatitude']) - 12.345678) < 0.0000001 && after['GPS:GPSLatitudeRef'] === 'S'
        && Math.abs(Math.abs(after['GPS:GPSLongitude']) - 45.123456) < 0.0000001 && after['GPS:GPSLongitudeRef'] === 'W',
      image: oldImage.sha256 === newImage.sha256 && oldImage.trailerSha256 === newImage.trailerSha256,
      binary: Object.values(binary).every(value => value.same),
      diagnostics: !before['ExifTool:Warning'] && !before['ExifTool:Error'] && !after['ExifTool:Warning'] && !after['ExifTool:Error'],
      metadata: unexpected.length === 0,
    };
    const report = { outcome, checks, audit, binary };
    if (process.env.PME_REQUIRE_OPTIONAL_EXIF_PRESERVATION === '1') {
      checks.optionalFields = [...allowed].every(key => !Object.hasOwn(before, key) || Object.hasOwn(after, key) && before[key] === after[key]);
    }
    await writeFile(`${dir}/${id}-local-report.json`, JSON.stringify(report, null, 2));
    const pass = Object.values(checks).every(Boolean);
    console.log(`Sample ${index + 1}: ${pass ? 'independent checks passed' : 'independent differences require review'}`);
    if (!pass) failed++;
  } catch (error) {
    failed++; await writeFile(`${dir}/${id}-error.txt`, String(error.stack || error));
    console.log(`Sample ${index + 1}: could not complete; review required`);
  } finally {
    try { run(['shell', 'rm', '-f', remote]); } catch {}
    try { run(['shell', 'run-as', pkg, 'rm', '-f', input, output, status]); } catch {}
  }
}
if (failed) process.exitCode = 1;
