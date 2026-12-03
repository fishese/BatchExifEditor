// Test-only ExifTool preservation probe; copies and detailed reports stay local.
import { execFileSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { auditXmpSample } from './sample-xmp-audit.js';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, EXIFTOOL: exiftool } = process.env;
const samples = process.argv.slice(2);
if (!adb || !serial || !exiftool || !samples.length) throw new Error('Specify a test device, ExifTool and explicit sample copies');
const pkg = 'cc.fishese.pme.spike', outputDir = '.tools/exiftool-xmp-sample'; await mkdir(outputDir, { recursive: true });
const run = args => execFileSync(adb, ['-s', serial, ...args], { maxBuffer: 64_000_000, stdio: ['ignore', 'pipe', 'pipe'] });
const digest = value => createHash('sha256').update(value).digest('hex');
async function verifyOnMain(id, sourcePath, stagedPath) {
  const app = 'cc.fishese.photometadataeditor', tmpBefore = `/data/local/tmp/pme-verify-before-${id}.jpg`, tmpAfter = `/data/local/tmp/pme-verify-after-${id}.jpg`;
  const before = `cache/pme-external-before-${id}.jpg`, after = `cache/pme-external-after-${id}.jpg`, resultFile = `cache/pme-external-result-${id}.txt`;
  try {
    run(['push', sourcePath, tmpBefore]); run(['push', stagedPath, tmpAfter]);
    run(['shell', 'run-as', app, 'cp', tmpBefore, before]); run(['shell', 'run-as', app, 'cp', tmpAfter, after]);
    const test = run(['shell', 'am', 'instrument', '-w', '-e', 'pmeExternalVerifyId', id, '-e', 'class', `${app}.ExternalDescriptionVerificationInstrumentedTest`, `${app}.test/androidx.test.runner.AndroidJUnitRunner`]).toString();
    if (!test.includes('OK (1 test)')) throw new Error('Combined verifier test failed');
    return run(['exec-out', 'run-as', app, 'cat', resultFile]).toString().trim();
  } finally {
    try { run(['shell', 'rm', '-f', tmpBefore, tmpAfter]); } catch {}
    try { run(['shell', 'run-as', app, 'rm', '-f', before, after, resultFile]); } catch {}
  }
}
let failures = 0;
for (const [index, sample] of samples.entries()) {
  const id = randomBytes(16).toString('hex'), remote = `/data/local/tmp/pme-exiftool-${id}.jpg`, outputPath = `${outputDir}/${id}-staged.jpg`;
  const before = await readFile(sample); if (before.length > 20_000_000) throw new Error('Sample exceeds test limit');
  try {
    run(['shell', 'am', 'force-stop', pkg]);
    run(['shell', 'run-as', pkg, 'rm', '-f', 'files/input.jpg', 'files/xmp-preserve.jpg', 'files/result.txt']);
    run(['push', sample, remote]); run(['shell', 'run-as', pkg, 'cp', remote, 'files/input.jpg']); run(['shell', 'rm', '-f', remote]);
    run(['shell', 'am', 'start', '-f', '0x10008000', '-n', `${pkg}/.SpikeActivity`, '--ez', 'xmpPreservation', 'true', '--es', 'testToken', id]);
    let status = '';
    for (let i = 0; i < 300; i++) {
      await new Promise(resolve => setTimeout(resolve, 200));
      try { const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString(); if (value.startsWith(`${id}:`)) { status = value.slice(id.length + 1); break; } } catch {}
    }
    if (status !== 'xmpPreservation=true') { await writeFile(`${outputDir}/${id}-local-result.txt`, status || 'timeout'); throw new Error('Experimental engine rejected or failed the copy'); }
    const after = run(['exec-out', 'run-as', pkg, 'cat', 'files/xmp-preserve.jpg']); await writeFile(outputPath, after);
    if (digest(await readFile(sample)) !== digest(before)) throw new Error('Input sample changed unexpectedly');
    const report = await auditXmpSample(exiftool, sample, outputPath, before, after);
    report.combinedVerifier = await verifyOnMain(id, sample, outputPath);
    if (report.combinedVerifier !== 'MATCHES_DRAFT') report.ok = false;
    await writeFile(`${outputDir}/${id}-local-report.json`, JSON.stringify(report, null, 2));
    console.log(`Sample ${index + 1}: ${report.ok ? 'tested; extracted components and readable metadata matched' : 'preservation differences require review'}`);
    if (!report.ok) failures++;
  } catch (error) { failures++; await writeFile(`${outputDir}/${id}-error.txt`, String(error.stack || error)); console.log(`Sample ${index + 1}: test failed or rejected; review required`); }
  finally {
    try { run(['shell', 'rm', '-f', remote]); } catch {}
    try { run(['shell', 'run-as', pkg, 'rm', '-f', 'files/input.jpg', 'files/xmp-preserve.jpg', 'files/result.txt']); } catch {}
  }
}
if (failures) process.exitCode = 1;
