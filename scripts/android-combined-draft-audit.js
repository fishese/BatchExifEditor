// Synthetic emulator fixtures only. Inputs and outputs are app-private copies.
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { fingerprint } from '../src/jpeg-fingerprint.js';

const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, EXIFTOOL: exiftool } = process.env;
if (!adb || !serial || !exiftool) throw new Error('Select an emulator and ExifTool');
const pkg = 'cc.fishese.photometadataeditor', id = randomBytes(16).toString('hex');
const cache = name => `cache/pme-audit-${name}-${id}.jpg`;
const folder = '.tools/combined-draft-audit';
const beforePath = `${folder}/${id}-before.jpg`, afterPath = `${folder}/${id}-after.jpg`;
const run = args => execFileSync(adb, ['-s', serial, ...args], { maxBuffer: 32_000_000 });
try {
  await mkdir(folder, { recursive: true });
  const result = run(['shell', 'am', 'instrument', '-w', '-e', 'pmeAuditId', id, '-e', 'class',
    `${pkg}.DescriptionStagePreparationInstrumentedTest#exportsSyntheticCopiesForIndependentAudit`,
    `${pkg}.test/androidx.test.runner.AndroidJUnitRunner`]).toString();
  if (!result.includes('OK (1 test)')) throw new Error('Synthetic draft preparation failed');
  await writeFile(beforePath, run(['exec-out', 'run-as', pkg, 'cat', cache('before')]));
  await writeFile(afterPath, run(['exec-out', 'run-as', pkg, 'cat', cache('after')]));
  const metadata = path => JSON.parse(execFileSync(exiftool, ['-config', 'android-spike/app/src/main/assets/pme-exiftool.config', '-json', '-n', '-G1', '-s', '-DateTimeOriginal', '-CreateDate',
    '-OffsetTimeOriginal', '-OffsetTimeDigitized', '-SubSecTimeOriginal', '-GPSLatitude', '-GPSLatitudeRef', '-GPSLongitude', '-GPSLongitudeRef', '-GPSImgDirection',
    '-GPSImgDirectionRef', '-XMP-dc:Description', '-XMP-pme:all', path], { maxBuffer: 1_000_000 }).toString())[0];
  const before = metadata(beforePath), after = metadata(afterPath);
  const checks = [
    after['ExifIFD:DateTimeOriginal'] === '2026:02:23 23:59:55',
    after['ExifIFD:CreateDate'] === '2026:02:23 23:59:55',
    after['ExifIFD:OffsetTimeOriginal'] === '+08:00',
    after['ExifIFD:OffsetTimeDigitized'] === '+08:00',
    String(after['ExifIFD:SubSecTimeOriginal']) === String(before['ExifIFD:SubSecTimeOriginal']),
    Math.abs(Math.abs(after['GPS:GPSLatitude']) - 12.345678) < 0.0000001 && after['GPS:GPSLatitudeRef'] === 'S',
    Math.abs(Math.abs(after['GPS:GPSLongitude']) - 45.123456) < 0.0000001 && after['GPS:GPSLongitudeRef'] === 'W',
    after['GPS:GPSImgDirection'] === before['GPS:GPSImgDirection'],
    after['GPS:GPSImgDirectionRef'] === before['GPS:GPSImgDirectionRef'],
    after['XMP-dc:Description'] === '珊瑚',
    after['XMP-pme:OriginalCaptureTime'] === '2026:02:24 00:00:05',
    after['XMP-pme:OriginalFileName'] === 'synthetic.jpg',
    after['XMP-pme:InitialJobId'] === 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    after['XMP-pme:LastAppliedCaptureTime'] === '2026:02:23 23:59:55',
  ];
  const oldImage = await fingerprint(beforePath), newImage = await fingerprint(afterPath);
  checks.push(oldImage.sha256 === newImage.sha256, oldImage.trailerSha256 === newImage.trailerSha256);
  if (checks.some(value => !value)) throw new Error(`Independent checks failed: ${checks.map((v, i) => v ? null : i + 1).filter(Boolean).join(', ')}`);
  if ((await readFile(beforePath)).length === 0) throw new Error('Synthetic source unavailable');
  console.log('Independent synthetic time, GPS, description, direction and image checks passed');
} finally {
  try { run(['shell', 'run-as', pkg, 'rm', '-f', cache('before'), cache('after')]); } catch {}
}
