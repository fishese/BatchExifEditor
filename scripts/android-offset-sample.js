// Deliberately uses a synthetic test timezone on a caller-provided photo copy.
// The real location is not inferred, and this is not a production writer.
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile, mkdir } from 'node:fs/promises';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { correctCameraTime } from '../src/time-and-assignment.js';
import { resolveWallTime } from '../src/timezone.js';
import { auditMetadata } from '../src/metadata-audit.js';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, EXIFTOOL: exiftool } = process.env;
const [source, mode = 'unique', expectation] = process.argv.slice(2);
if (!adb || !serial || !exiftool || !source) throw new Error('Missing emulator, ExifTool, or test copy');
if (!['unique', 'combined', 'keep', 'all'].includes(mode)) throw new Error('Unsupported test mode');
if (expectation && (expectation !== '--expect-caption-review' || mode !== 'all')) throw new Error('Unsupported expectation');
const pkg = 'cc.fishese.pme.spike', zone = 'America/Los_Angeles', dir = '.tools/offset-sample';
await mkdir(dir, { recursive: true });
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 });
const tool = args => execFileSync(exiftool, ['-config', 'android-spike/app/src/main/assets/pme-exiftool.config', ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 });
const meta = file => JSON.parse(tool(['-j', '-G1', '-s', '-DateTimeOriginal', '-CreateDate', '-ModifyDate', '-OffsetTime', '-OffsetTimeOriginal', '-OffsetTimeDigitized', '-SubSecTimeOriginal', '-SubSecTimeDigitized', '-XMP-xmpMM:PreservedFileName', '-XMP-pme:all', file]).toString())[0];
const sourceBytes = await readFile(source), prior = meta(source), original = prior['ExifIFD:DateTimeOriginal'];
if (typeof original !== 'string' || prior['ExifIFD:CreateDate'] !== original) throw new Error('Unsupported test fixture');
const wall = original.slice(0, 10).replaceAll(':', '-') + 'T' + original.slice(11);
const expected = seconds => {
  const corrected = correctCameraTime(wall, seconds), resolved = resolveWallTime(corrected, zone);
  if (resolved.status !== 'unique') throw new Error('Test timestamp is not uniquely resolved');
  const offset = resolved.candidates[0].offsetMinutes, absolute = Math.abs(offset);
  return { corrected: corrected.slice(0, 10).replaceAll('-', ':') + ' ' + corrected.slice(11), offset: `${offset < 0 ? '-' : '+'}${String(Math.floor(absolute / 60)).padStart(2, '0')}:${String(absolute % 60).padStart(2, '0')}` };
};
const firstExpected = expected(3600), redoExpected = expected(14400);
run(['push', source, '/data/local/tmp/pme-offset-sample.jpg']);
try { run(['shell', 'run-as', pkg, 'cp', '/data/local/tmp/pme-offset-sample.jpg', 'files/input.jpg']); }
finally { run(['shell', 'rm', '-f', '/data/local/tmp/pme-offset-sample.jpg']); }
run(['shell', 'am', 'force-stop', pkg]); run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
const token = randomUUID();
run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'offsetCase', mode, '--es', 'testToken', token]);
let status = '';
for (let i = 0; i < 300; i++) {
  await new Promise(resolve => setTimeout(resolve, 200));
  const result = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString();
  if (result.startsWith(`${token}:`)) { status = result.slice(token.length + 1); break; }
}
const input = run(['exec-out', 'run-as', pkg, 'cat', 'files/input.jpg']), first = run(['exec-out', 'run-as', pkg, 'cat', 'files/offset-first.jpg']);
if (expectation === '--expect-caption-review') {
  if (status !== 'error: java.lang.Exception: Alternate description requires review' || !input.equals(sourceBytes) || !first.equals(sourceBytes) || !(await readFile(source)).equals(sourceBytes)) throw new Error('Caption review did not reject the combined operation unchanged');
  console.log('Combined experiment rejected a caption conflict before changing the test copy.');
  process.exit(0);
}
if (status !== `offsetPassed=${mode} first=${firstExpected.offset} redo=${redoExpected.offset} noOp=true baseline=true`) throw new Error(`Experiment rejected or failed: ${status || 'timeout'}`);
const repeat = run(['exec-out', 'run-as', pkg, 'cat', 'files/offset-repeat.jpg']), redo = run(['exec-out', 'run-as', pkg, 'cat', 'files/offset-redo.jpg']);
if (!input.equals(sourceBytes) || !repeat.equals(first) || !(await readFile(source)).equals(sourceBytes)) throw new Error('Input or no-op verification failed');
const firstPath = `${dir}/first.jpg`, redoPath = `${dir}/redo.jpg`;
await writeFile(firstPath, first); await writeFile(redoPath, redo);
const [firstMeta, redoMeta] = [meta(firstPath), meta(redoPath)];
for (const [value, wanted] of [[firstMeta, firstExpected], [redoMeta, redoExpected]]) {
  if (value['ExifIFD:DateTimeOriginal'] !== wanted.corrected || value['ExifIFD:CreateDate'] !== wanted.corrected || value['ExifIFD:OffsetTimeOriginal'] !== wanted.offset || value['ExifIFD:OffsetTimeDigitized'] !== wanted.offset || value['ExifIFD:OffsetTime'] !== prior['ExifIFD:OffsetTime'] || value['IFD0:ModifyDate'] !== prior['IFD0:ModifyDate'] || value['XMP-pme:OriginalCaptureTime'] !== original || value['XMP-pme:OriginalOffsetTime'] !== prior['ExifIFD:OffsetTimeOriginal'] || value['XMP-pme:LastAppliedZone'] !== zone || value['XMP-pme:LastAppliedOffsetTime'] !== wanted.offset) throw new Error('Independent time and provenance readback failed');
  if (prior['ExifIFD:SubSecTimeOriginal'] !== undefined && String(value['XMP-pme:OriginalSubseconds']) !== String(prior['ExifIFD:SubSecTimeOriginal'])) throw new Error('Original subseconds changed');
  if (prior['XMP-xmpMM:PreservedFileName'] && value['XMP-xmpMM:PreservedFileName'] !== prior['XMP-xmpMM:PreservedFileName']) throw new Error('Existing preserved filename changed');
}
const sorted = object => JSON.stringify(Object.fromEntries(Object.entries(object).filter(([key]) => key !== 'SourceFile').sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0)));
const gps = file => JSON.parse(tool(['-j', '-n', '-G1', '-s', '-GPS:all', file]).toString())[0];
const originalGps = gps(source), firstGps = gps(firstPath), redoGps = gps(redoPath);
if (mode === 'combined' || mode === 'all') {
  const changed = new Set(['SourceFile', 'GPS:GPSVersionID', 'GPS:GPSLatitude', 'GPS:GPSLongitude', 'GPS:GPSLatitudeRef', 'GPS:GPSLongitudeRef']);
  for (const result of [firstGps, redoGps]) {
    if (result['GPS:GPSLatitude'] !== 0 || result['GPS:GPSLongitude'] !== 114 || result['GPS:GPSLatitudeRef'] !== 'N' || result['GPS:GPSLongitudeRef'] !== 'E') throw new Error('Synthetic replacement coordinates were not read back');
    for (const key of Object.keys(originalGps)) if (!changed.has(key) && JSON.stringify(originalGps[key]) !== JSON.stringify(result[key])) throw new Error('Unrelated GPS metadata changed');
  }
} else if (sorted(originalGps) !== sorted(firstGps) || sorted(originalGps) !== sorted(redoGps)) throw new Error('Existing GPS metadata changed');
const xmp = file => JSON.parse(tool(['-j', '-G1', '-s', '-a', '-XMP:all', file]).toString())[0];
const priorXmp = xmp(source), firstXmp = xmp(firstPath), redoXmp = xmp(redoPath);
for (const key of Object.keys(priorXmp)) if (key.startsWith('XMP-') && !(mode === 'all' && key === 'XMP-dc:Description') && (JSON.stringify(priorXmp[key]) !== JSON.stringify(firstXmp[key]) || JSON.stringify(priorXmp[key]) !== JSON.stringify(redoXmp[key]))) throw new Error('Existing XMP metadata changed');
if (mode === 'all' && (firstXmp['XMP-dc:Description'] !== '珊瑚テスト' || redoXmp['XMP-dc:Description'] !== '珊瑚テスト')) throw new Error('Unicode description readback failed');
const binaryStates = { first: {}, redo: {} };
for (const tag of ['MakerNotes', 'ThumbnailImage', 'PreviewImage', 'ICC_Profile']) {
  const before = tool(['-b', `-${tag}`, source]);
  for (const [stage, path] of [['first', firstPath], ['redo', redoPath]]) {
    const after = tool(['-b', `-${tag}`, path]);
    binaryStates[stage][tag] = before.length === 0 ? 'not extracted' : before.equals(after) ? 'same' : 'changed';
    if (binaryStates[stage][tag] === 'changed') throw new Error(`Extracted ${tag} changed`);
  }
}
const [before, afterFirst, afterRedo] = await Promise.all([fingerprint(source), fingerprint(firstPath), fingerprint(redoPath)]);
if ([afterFirst, afterRedo].some(value => value.sha256 !== before.sha256 || value.trailerLength !== before.trailerLength || value.trailerSha256 !== before.trailerSha256)) throw new Error('Coded image or trailer changed');
const inventory = path => JSON.parse(tool(['-j', '-e', '-a', '-G1:4', '-s', '-u', '-ee', '-api', 'RequestAll=3', path]).toString())[0];
const originalInventory = inventory(source), auditReports = [];
for (const [stage, path] of [['first', firstPath], ['redo', redoPath]]) {
  const after = inventory(path), verifiedBinary = Object.fromEntries(Object.entries(binaryStates[stage]).map(([tag, state]) => [tag, state === 'same']));
  const audit = auditMetadata(originalInventory, after, { captureTime: true, gpsMode: ['combined', 'all'].includes(mode) ? 'replace' : 'keep', description: mode === 'all', verifiedBinary });
  const diagnostic = data => Object.keys(data).some(key => /^ExifTool:(?:Copy[0-9]+:)?(?:Warning|Error)$/.test(key));
  auditReports.push({ stage, audit, binary: binaryStates[stage], warning: diagnostic(originalInventory) || diagnostic(after) });
}
await writeFile(`${dir}/metadata-audit.json`, JSON.stringify(auditReports, null, 2));
if (auditReports.some(report => report.warning || report.audit.unexpected.length)) throw new Error('Full readable metadata audit requires local review');
console.log(`Timezone experiment (${mode}) passed on a supplied-photo copy; synthetic test timezone and coordinates only.`);
