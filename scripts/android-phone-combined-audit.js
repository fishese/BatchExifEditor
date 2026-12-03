// Synthetic fixture only: phone shared storage stays within testexif.
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { mkdir, writeFile } from 'node:fs/promises';
import { fingerprint } from '../src/jpeg-fingerprint.js';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, PME_PHONE_TEST_FOLDER: folder, EXIFTOOL: exiftool } = process.env;
if (!adb || !serial || folder !== 'testexif' || !exiftool) throw new Error('Select the authorized phone, testexif folder and ExifTool');
const pkg = 'cc.fishese.photometadataeditor', id = randomBytes(16).toString('hex');
const remote = kind => `cache/pme-phone-audit-${kind}-${id}.jpg`;
const destination = kind => `.tools/phone-combined-audit/${id}-${kind}.jpg`;
const run = args => execFileSync(adb, ['-s', serial, ...args], { maxBuffer: 32_000_000, timeout: 120000 });
try {
  await mkdir('.tools/phone-combined-audit', { recursive: true });
  const result = run(['shell', 'am', 'instrument', '-w', '-e', 'pmePhoneTest', 'true', '-e', 'pmeFixtureId', id, '-e', 'pmeExportAudit', 'true',
    '-e', 'class', `${pkg}.PhoneTestFolderInstrumentedTest#writeAndRecoverSyntheticPhotoInTestFolder`, `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]).toString();
  if (!result.includes('OK (1 test)')) throw new Error(`Phone audit fixture failed; retain any unresolved backup ${id}: ${result}`);
  for (const kind of ['before', 'after']) await writeFile(destination(kind), run(['exec-out', 'run-as', pkg, 'cat', remote(kind)]));
  const metadata = path => JSON.parse(execFileSync(exiftool, ['-config', 'android-spike/app/src/main/assets/pme-exiftool.config', '-json', '-n', '-G1', '-s', '-DateTimeOriginal',
    '-OffsetTimeOriginal', '-SubSecTimeOriginal', '-GPSLatitude', '-GPSLatitudeRef', '-GPSLongitude', '-GPSLongitudeRef', '-XMP-dc:Description', '-XMP-pme:all', path], { maxBuffer: 1_000_000 }).toString())[0];
  const before = metadata(destination('before')), after = metadata(destination('after'));
  const checks = [
    before['ExifIFD:DateTimeOriginal'] === '2026:02:24 00:00:05',
    after['ExifIFD:DateTimeOriginal'] === '2026:02:23 23:59:55',
    after['ExifIFD:OffsetTimeOriginal'] === '+08:00',
    String(after['ExifIFD:SubSecTimeOriginal']) === '123',
    Math.abs(Math.abs(after['GPS:GPSLatitude']) - 12.345678) < 0.0000001 && after['GPS:GPSLatitudeRef'] === 'S',
    Math.abs(Math.abs(after['GPS:GPSLongitude']) - 45.123456) < 0.0000001 && after['GPS:GPSLongitudeRef'] === 'W',
    after['XMP-dc:Description'] === 'Synthetic phone test 珊瑚',
    after['XMP-pme:OriginalCaptureTime'] === '2026:02:24 00:00:05',
    after['XMP-pme:OriginalFileName'] === `pme-phone-recovery-${id}.jpg`,
    after['XMP-pme:LastAppliedCaptureTime'] === '2026:02:23 23:59:55',
  ];
  const priorImage = await fingerprint(destination('before')), editedImage = await fingerprint(destination('after'));
  checks.push(priorImage.sha256 === editedImage.sha256, priorImage.trailerSha256 === editedImage.trailerSha256);
  if (checks.some(value => !value)) throw new Error(`Independent phone checks failed: ${checks.map((v, i) => v ? null : i + 1).filter(Boolean).join(', ')}`);
  console.log('Independent phone time, GPS, description, provenance, image and trailer checks passed');
} finally {
  try { run(['shell', 'run-as', pkg, 'rm', '-f', remote('before'), remote('after')]); } catch {}
}
