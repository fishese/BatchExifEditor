// Audits one explicitly selected testexif sample copy. Results stay local and ignored.
import { execFileSync } from 'node:child_process';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { auditMetadata } from '../src/metadata-audit.js';
import { correctCameraTime } from '../src/time-and-assignment.js';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { jpegFrameDimensions } from '../src/jpeg-frame-dimensions.js';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, PME_PHONE_SAMPLE_ID: id, PME_PHONE_TEST_FOLDER: folder, EXIFTOOL: exiftool, PME_PHONE_TEST_PACKAGE: testPackage } = process.env;
if (!adb || !serial || folder !== 'testexif' || !exiftool || !/^[a-f0-9]{32}$/.test(id || '')) throw new Error('Select the authorized phone and an explicit sample test ID');
const pkg = testPackage || 'cc.fishese.photometadataeditor', dir = '.tools/phone-sample-audit';
if (!['cc.fishese.photometadataeditor', 'cc.fishese.photometadataeditor.phoneacceptance'].includes(pkg)) throw new Error('Unexpected phone test package');
const remote = kind => `cache/pme-phone-sample-${kind}-${id}.jpg`;
const path = kind => `${dir}/${id}-${kind}.jpg`;
const run = args => execFileSync(adb, ['-s', serial, ...args], { maxBuffer: 32_000_000, timeout: 120000 });
const tool = args => execFileSync(exiftool, ['-config', 'android-spike/app/src/main/assets/pme-exiftool.config', ...args], { maxBuffer: 64_000_000 });
let passed = false;
try {
  await mkdir(dir, { recursive: true });
  for (const kind of ['before', 'after']) await writeFile(path(kind), run(['exec-out', 'run-as', pkg, 'cat', remote(kind)]));
  const inventory = file => JSON.parse(tool(['-json', '-n', '-a', '-G1', '-s', '-u', '-ee', '-api', 'RequestAll=3', file]))[0];
  const before = inventory(path('before')), after = inventory(path('after')), binary = {};
  for (const tag of ['MakerNotes', 'ThumbnailImage', 'PreviewImage', 'ICC_Profile']) {
    const original = tool(['-b', `-${tag}`, path('before')]), edited = tool(['-b', `-${tag}`, path('after')]);
    binary[tag] = { extracted: original.length > 0, same: original.equals(edited) };
  }
  const originalBytes = await readFile(path('before'));
  const audit = auditMetadata(before, after, { captureTime: true, gpsMode: 'replace', description: true,
    addedFrameDimensions: jpegFrameDimensions(originalBytes), verifiedBinary: {
      ThumbnailImage: binary.ThumbnailImage.extracted && binary.ThumbnailImage.same,
      PreviewImage: binary.PreviewImage.extracted && binary.PreviewImage.same,
    } });
  const allowed = new Set(['ExifIFD:AmbientTemperature', 'ExifIFD:Pressure', 'ExifIFD:WaterDepth', 'ExifIFD:Acceleration', 'IFD0:Rating', 'InteropIFD:InteropVersion']);
  const unexpected = audit.unexpected.filter(item => !(item.change === 'removed' && allowed.has(item.key)));
  const start = before['ExifIFD:DateTimeOriginal'];
  const wall = typeof start === 'string' ? start.replace(/^(\d{4}):(\d{2}):(\d{2}) /, '$1-$2-$3T') : '';
  const corrected = correctCameraTime(wall, 10).slice(0, 19).replace(/^(\d{4})-(\d{2})-(\d{2})T/, '$1:$2:$3 ');
  const originalImage = await fingerprint(path('before')), editedImage = await fingerprint(path('after'));
  const checks = {
    time: after['ExifIFD:DateTimeOriginal'] === corrected,
    offset: after['ExifIFD:OffsetTimeOriginal'] === '+08:00',
    description: after['XMP-dc:Description'] === '珊瑚 test',
    baseline: after['XMP-pme:OriginalCaptureTime'] === start,
    gps: Math.abs(Math.abs(after['GPS:GPSLatitude']) - 12.345678) < 0.0000001 && after['GPS:GPSLatitudeRef'] === 'S'
      && Math.abs(Math.abs(after['GPS:GPSLongitude']) - 45.123456) < 0.0000001 && after['GPS:GPSLongitudeRef'] === 'W',
    image: originalImage.sha256 === editedImage.sha256 && originalImage.trailerSha256 === editedImage.trailerSha256,
    binary: Object.values(binary).every(value => value.same),
    diagnostics: !before['ExifTool:Warning'] && !before['ExifTool:Error'] && !after['ExifTool:Warning'] && !after['ExifTool:Error'],
    metadata: unexpected.length === 0,
  };
  if (process.env.PME_EXPECT_PRESERVED_FIELDS === '1') {
    checks.optionalFields = [...allowed].every(key => !Object.hasOwn(before, key) || Object.hasOwn(after, key) && before[key] === after[key]);
  }
  await writeFile(`${dir}/${id}-local-report.json`, JSON.stringify({ checks, audit, binary }, null, 2));
  if (Object.values(checks).some(value => !value)) throw new Error(`Independent checks require review: ${Object.keys(checks).filter(key => !checks[key]).join(', ')}`);
  passed = true;
  console.log('Independent sample time, GPS, description, provenance, image and preservation checks passed');
} finally {
  if (passed) try { run(['shell', 'run-as', pkg, 'rm', '-f', remote('before'), remote('after')]); } catch {}
}
