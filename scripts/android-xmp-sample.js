// Explicit sample copies only; detailed metadata reports and output stay local.
import { execFileSync } from 'node:child_process';
import { randomBytes, createHash } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { auditXmpSample } from './sample-xmp-audit.js';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, EXIFTOOL: exiftool } = process.env;
const samples = process.argv.slice(2);
if (!adb || !serial || !exiftool || !samples.length) throw new Error('Specify a test device, ExifTool and explicit sample copies');
const pkg = 'cc.fishese.photometadataeditor';
const run = args => execFileSync(adb, ['-s', serial, ...args], { maxBuffer: 64_000_000, stdio: ['ignore', 'pipe', 'pipe'] });
const digest = value => createHash('sha256').update(value).digest('hex');
const outputDir = '.tools/xmp-sample-audit'; await mkdir(outputDir, { recursive: true });
let failures = 0;
for (const [index, sample] of samples.entries()) {
  const id = randomBytes(16).toString('hex'), remote = `/data/local/tmp/pme-xmp-${id}.jpg`;
  const input = `cache/pme-xmp-input-${id}.jpg`, output = `cache/pme-xmp-output-${id}.jpg`, statusFile = `cache/pme-xmp-result-${id}.txt`, detailFile = `cache/pme-xmp-detail-${id}.txt`;
  const outputPath = `${outputDir}/${id}-staged.jpg`, before = await readFile(sample);
  if (before.length > 20_000_000) throw new Error('Sample exceeds test limit');
  try {
    run(['push', sample, remote]);
    run(['shell', 'run-as', pkg, 'cp', remote, input]);
    run(['shell', 'rm', '-f', remote]);
    const result = run(['shell', 'am', 'instrument', '-w', '-e', 'pmeSampleId', id, '-e', 'class', 'cc.fishese.photometadataeditor.RepresentativeXmpDraftInstrumentedTest', `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]).toString();
    if (!result.includes('OK (1 test)')) { await writeFile(`${outputDir}/${id}-instrumentation.txt`, result); throw new Error('Android sample-copy test failed'); }
    const status = run(['exec-out', 'run-as', pkg, 'cat', statusFile]).toString().trim();
    if (status !== 'tested' && status !== 'tested-with-warnings') {
      try { await writeFile(`${outputDir}/${id}-local-rejection.txt`, run(['exec-out', 'run-as', pkg, 'cat', detailFile])); } catch {}
      if (status === 'unsupported-dimension-repair' || status === 'rejected-exif-changes') {
        try { const staged = run(['exec-out', 'run-as', pkg, 'cat', output]); if (staged[0] === 0xff && staged[1] === 0xd8) await writeFile(`${outputDir}/${id}-rejected.jpg`, staged); } catch {}
      }
      console.log(`Sample ${index + 1}: ${status} (left unchanged)`); failures++; continue;
    }
    const after = run(['exec-out', 'run-as', pkg, 'cat', output]); await writeFile(outputPath, after);
    if (digest(await readFile(sample)) !== digest(before)) throw new Error('Input sample changed unexpectedly');
    const report = await auditXmpSample(exiftool, sample, outputPath, before, after);
    if (status === 'tested-with-warnings') report.nativeWarnings = run(['exec-out', 'run-as', pkg, 'cat', detailFile]).toString().trim();
    await writeFile(`${outputDir}/${id}-local-report.json`, JSON.stringify(report, null, 2));
    const approved = new Set(['ExifIFD:AmbientTemperature', 'ExifIFD:Pressure', 'ExifIFD:WaterDepth', 'ExifIFD:Acceleration', 'IFD0:Rating', 'InteropIFD:InteropVersion']);
    const onlyApprovedRemovals = report.audit.unexpected.length > 0 && report.audit.unexpected.every(item => item.change === 'removed' && approved.has(item.key));
    const remainingChecksPass = report.image.codedSame && report.image.trailerSame && Object.values(report.binary).every(value => value.same);
    const acceptedWithWarnings = status === 'tested-with-warnings' && onlyApprovedRemovals && remainingChecksPass;
    console.log(`Sample ${index + 1}: ${report.ok ? 'tested; extracted components and readable metadata matched' : acceptedWithWarnings ? 'tested; approved removals require a warning' : 'preservation differences require review'}`);
    if (!report.ok && !acceptedWithWarnings) failures++;
  } catch (error) { failures++; await writeFile(`${outputDir}/${id}-error.txt`, String(error.stack || error)); console.log(`Sample ${index + 1}: test failed; review required`); }
  finally {
    try { run(['shell', 'rm', '-f', remote]); } catch {}
    try { run(['shell', 'run-as', pkg, 'rm', '-f', input, output, statusFile, detailFile]); } catch {}
  }
}
if (failures) process.exitCode = 1;
