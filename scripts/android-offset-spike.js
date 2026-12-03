// Synthetic fixtures only. This experiment does not authorize photo edits.
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { copyFile, mkdir, readFile, writeFile } from 'node:fs/promises';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { putPrivateFixture } from './adb-private-fixture.js';
const { ANDROID_ADB: adb, ANDROID_SERIAL: serial, EXIFTOOL: exiftool } = process.env;
if (!adb || !serial || !exiftool) throw new Error('Missing emulator or ExifTool configuration');
const cases = [
  { mode: 'unconfirmed', fixture: 'unique', rejection: 'Timezone not confirmed' },
  { mode: 'gap', fixture: 'gap', rejection: 'Nonexistent local time' },
  { mode: 'overlap', fixture: 'overlap', rejection: 'Repeated local time requires selection' },
  { mode: 'invalid-subseconds', fixture: 'invalid-subseconds', rejection: 'Invalid EXIF subseconds' },
  { mode: 'invalid-offset', fixture: 'invalid-offset', rejection: 'Existing offsets require review' },
  { mode: 'metadata-warning', fixture: 'metadata-warning', rejection: 'Metadata parser reported a warning or error' },
  { mode: 'description-exif', fixture: 'description-exif', rejection: 'Alternate description requires review' },
  { mode: 'description-iptc', fixture: 'description-iptc', rejection: 'Alternate description requires review' },
  { mode: 'description-xmp', fixture: 'description-xmp', rejection: 'Alternate description requires review' },
  { mode: 'location-altitude', fixture: 'location-altitude', rejection: 'Unsupported alternate location metadata' },
  { mode: 'location-iptc', fixture: 'location-iptc', rejection: 'Unsupported alternate location metadata' },
  { mode: 'location-xmp', fixture: 'location-xmp', rejection: 'Unsupported alternate location metadata' },
  { mode: 'unique', fixture: 'unique', first: '-07:00', redo: '-08:00' },
  { mode: 'negative', fixture: 'unique', first: '-07:00', redo: '-07:00' },
  { mode: 'early', fixture: 'overlap', first: '-07:00', redo: '-07:00' },
  { mode: 'late', fixture: 'overlap', first: '-08:00', redo: '-07:00' },
  { mode: 'switch', fixture: 'unique', first: '-07:00', redo: '+08:00', redoZone: 'Asia/Hong_Kong' },
  { mode: 'unique-missing', fixture: 'missing', first: '-07:00', redo: '-08:00', missingOriginal: true },
  { mode: 'leading', fixture: 'leading', first: '-07:00', redo: '-08:00', subseconds: '001230000' },
  { mode: 'combined', fixture: 'gps', first: '-07:00', redo: '-08:00', gpsMode: 'replace' },
  { mode: 'keep', fixture: 'gps', first: '-07:00', redo: '-08:00', gpsMode: 'keep' },
  { mode: 'south', fixture: 'gps', first: '-07:00', redo: '-08:00', gpsMode: 'south' },
  { mode: 'decimal', fixture: 'gps', first: '-07:00', redo: '-08:00', gpsMode: 'decimal' },
  { mode: 'all', fixture: 'xmp', first: '-07:00', redo: '-08:00', gpsMode: 'replace', description: true },
  { mode: 'tampered', fixture: 'unique', tampered: true },
  { mode: 'lost-baseline', fixture: 'unique', tampered: true },
  { mode: 'altered-subseconds', fixture: 'unique', tampered: true },
];
const requested = process.argv.slice(2);
if (requested.some(mode => !cases.some(item => item.mode === mode))) throw new Error('Unknown timezone test case');
const selectedCases = requested.length ? cases.filter(item => requested.includes(item.mode)) : cases;
const pkg = 'cc.fishese.pme.spike', dir = '.tools/offset-results';
await mkdir(dir, { recursive: true });
const run = args => execFileSync(adb, ['-s', serial, ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 });
const tool = args => execFileSync(exiftool, ['-config', 'android-spike/app/src/main/assets/pme-exiftool.config', ...args], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 100_000_000 });
const metadata = file => JSON.parse(tool(['-j', '-G1', '-s', '-DateTimeOriginal', '-CreateDate', '-ModifyDate', '-OffsetTime', '-OffsetTimeOriginal', '-OffsetTimeDigitized', '-SubSecTimeOriginal', '-SubSecTimeDigitized', '-XMP-xmpMM:PreservedFileName', '-XMP-pme:all', file]).toString())[0];
run(['shell', 'run-as', pkg, 'mkdir', '-p', 'files']);
if (selectedCases.some(item => item.mode === 'metadata-warning')) {
  const destination = '.tools/pme-zone-metadata-warning.jpg';
  await copyFile('.tools/pme-zone-unique.jpg', destination);
  tool(['-overwrite_original', '-IFD0:Make=synthetic camera with long name', destination]);
  const image = await readFile(destination);
  let position = 2, changed = false;
  while (position + 4 <= image.length && image[position] === 0xff) {
    const marker = image[position + 1], length = image.readUInt16BE(position + 2), end = position + 2 + length;
    if (marker === 0xda || end > image.length || length < 2) break;
    if (marker === 0xe1 && image.subarray(position + 4, position + 10).equals(Buffer.from('Exif\0\0', 'binary'))) {
      const base = position + 10, little = image.subarray(base, base + 2).toString() === 'II';
      const u16 = at => little ? image.readUInt16LE(at) : image.readUInt16BE(at);
      const u32 = at => little ? image.readUInt32LE(at) : image.readUInt32BE(at);
      const directory = base + u32(base + 4), count = u16(directory);
      for (let i = 0; i < count; i++) {
        const entry = directory + 2 + i * 12;
        if (entry + 12 > end) throw new Error('Invalid synthetic EXIF directory');
        if (u16(entry) === 0x010f) { if (little) image.writeUInt32LE(0xfffffff0, entry + 8); else image.writeUInt32BE(0xfffffff0, entry + 8); changed = true; break; }
      }
      break;
    }
    position = end;
  }
  if (!changed) throw new Error('Synthetic Make tag was not found');
  await writeFile(destination, image);
  const metadata = JSON.parse(tool(['-j', '-G1', '-s', '-Warning', '-DateTimeOriginal', destination]).toString())[0];
  if (!metadata['ExifTool:Warning'] || !metadata['ExifIFD:DateTimeOriginal']) throw new Error('Synthetic warning or valid capture timestamp missing');
}
for (const item of selectedCases.filter(item => item.mode.startsWith('description-'))) {
  const destination = `.tools/pme-zone-${item.fixture}.jpg`;
  const tag = { 'description-exif': 'IFD0:ImageDescription', 'description-iptc': 'IPTC:Caption-Abstract', 'description-xmp': 'XMP-tiff:ImageDescription' }[item.mode];
  await copyFile('.tools/pme-zone-xmp.jpg', destination);
  tool(['-overwrite_original', `-${tag}=synthetic alternate caption`, destination]);
  const found = JSON.parse(tool(['-j', '-G1', '-s', `-${tag}`, destination]).toString())[0];
  if (!Object.keys(found).some(key => key !== 'SourceFile')) throw new Error(`Failed to create ${item.mode} fixture`);
}
for (const item of selectedCases.filter(item => item.mode.startsWith('location-'))) {
  const destination = `.tools/pme-zone-${item.fixture}.jpg`;
  const tag = { 'location-altitude': 'GPS:GPSAltitude', 'location-iptc': 'IPTC:City', 'location-xmp': 'XMP-photoshop:City' }[item.mode];
  await copyFile('.tools/pme-zone-gps.jpg', destination);
  tool(['-overwrite_original', `-${tag}=${item.mode === 'location-altitude' ? '15' : 'Synthetic city'}`, destination]);
  const found = JSON.parse(tool(['-j', '-G1', '-s', `-${tag}`, destination]).toString())[0];
  if (!Object.keys(found).some(key => key !== 'SourceFile')) throw new Error(`Failed to create ${item.mode} fixture`);
}
for (const item of selectedCases) {
  const source = `.tools/pme-zone-${item.fixture}.jpg`, sourceBytes = await readFile(source), prior = metadata(source);
  putPrivateFixture(adb, serial, pkg, 'input.jpg', sourceBytes);
  run(['shell', 'am', 'force-stop', pkg]); run(['shell', 'run-as', pkg, 'rm', '-f', 'files/result.txt']);
  const token = randomUUID();
  run(['shell', 'am', 'start', '-n', `${pkg}/.SpikeActivity`, '--es', 'offsetCase', item.mode, '--es', 'testToken', token]);
  let status = '';
  for (let i = 0; i < 300; i++) {
    await new Promise(resolve => setTimeout(resolve, 200));
    const value = run(['exec-out', 'run-as', pkg, 'cat', 'files/result.txt']).toString();
    if (value.startsWith(`${token}:`)) { status = value.slice(token.length + 1); break; }
  }
  const input = run(['exec-out', 'run-as', pkg, 'cat', 'files/input.jpg']);
  const first = run(['exec-out', 'run-as', pkg, 'cat', 'files/offset-first.jpg']);
  if (!input.equals(sourceBytes)) throw new Error(`${item.mode}: input changed`);
  if (item.rejection) {
    if (status !== `offsetRejected=${item.rejection} unchanged=true` || !first.equals(sourceBytes)) throw new Error(`${item.mode}: expected rejection failed (${status})`);
    console.log(`Synthetic timezone ${item.mode}: rejected unchanged`); continue;
  }
  if (item.tampered) {
    if (status !== `offsetTampered=${item.mode} rejected unchanged=true`) throw new Error(`${item.mode}: expected tampering rejection failed (${status})`);
    console.log(`Synthetic timezone ${item.mode}: rejected unchanged`); continue;
  }
  if (status !== `offsetPassed=${item.mode} first=${item.first} redo=${item.redo} noOp=true baseline=true`) throw new Error(`${item.mode}: experiment failed (${status})`);
  const repeat = run(['exec-out', 'run-as', pkg, 'cat', 'files/offset-repeat.jpg']);
  const redo = run(['exec-out', 'run-as', pkg, 'cat', 'files/offset-redo.jpg']);
  if (!repeat.equals(first)) throw new Error(`${item.mode}: no-op changed bytes`);
  const firstPath = `${dir}/${item.mode}-first.jpg`, redoPath = `${dir}/${item.mode}-redo.jpg`;
  await writeFile(firstPath, first); await writeFile(redoPath, redo);
  const [firstMeta, redoMeta] = [metadata(firstPath), metadata(redoPath)];
  const firstSeconds = item.mode === 'negative' ? -3600 : 3600;
  const redoSeconds = item.mode === 'negative' ? -7200 : item.mode === 'switch' ? 3600 : ['early', 'late'].includes(item.mode) ? 7200 : 14400;
  const expectedTime = seconds => {
    const source = prior['ExifIFD:DateTimeOriginal'];
    if (typeof source !== 'string' || !/^\d{4}:\d{2}:\d{2} \d{2}:\d{2}:\d{2}$/.test(source)) throw new Error('Invalid synthetic capture time');
    const iso = source.slice(0, 10).replaceAll(':', '-') + 'T' + source.slice(11) + 'Z';
    return new Date(Date.parse(iso) - seconds * 1000).toISOString().slice(0, 19).replace('T', ' ').replaceAll('-', ':');
  };
  for (const [meta, offset, zone, seconds] of [[firstMeta, item.first, 'America/Los_Angeles', firstSeconds], [redoMeta, item.redo, item.redoZone || 'America/Los_Angeles', redoSeconds]]) {
    const originalOffset = item.missingOriginal ? meta['XMP-pme:OriginalOffsetTime'] === undefined && meta['XMP-pme:OriginalOffsetTimeStatus'] === 'missing' : meta['XMP-pme:OriginalOffsetTime'] === '+08:00' && meta['XMP-pme:OriginalOffsetTimeStatus'] === 'present';
    const expectedSubseconds = item.subseconds || '123';
    const originalSubseconds = item.missingOriginal ? meta['XMP-pme:OriginalSubseconds'] === undefined && meta['XMP-pme:OriginalSubsecondsStatus'] === 'missing' && meta['ExifIFD:SubSecTimeOriginal'] === undefined && meta['ExifIFD:SubSecTimeDigitized'] === undefined : String(meta['XMP-pme:OriginalSubseconds']) === expectedSubseconds && meta['XMP-pme:OriginalSubsecondsStatus'] === 'present' && String(meta['ExifIFD:SubSecTimeOriginal']) === expectedSubseconds && String(meta['ExifIFD:SubSecTimeDigitized']) === expectedSubseconds;
    if (meta['ExifIFD:DateTimeOriginal'] !== expectedTime(seconds) || meta['ExifIFD:CreateDate'] !== expectedTime(seconds) || meta['ExifIFD:OffsetTimeOriginal'] !== offset || meta['ExifIFD:OffsetTimeDigitized'] !== offset || meta['ExifIFD:OffsetTime'] !== prior['ExifIFD:OffsetTime'] || meta['IFD0:ModifyDate'] !== prior['IFD0:ModifyDate'] || meta['XMP-pme:OriginalCaptureTime'] !== prior['ExifIFD:DateTimeOriginal'] || !originalOffset || !originalSubseconds || meta['XMP-pme:LastAppliedOffsetTime'] !== offset || meta['XMP-pme:LastAppliedZone'] !== zone || meta['XMP-xmpMM:PreservedFileName'] !== 'third-party.jpg') throw new Error(`${item.mode}: independent metadata readback failed`);
  }
  if (item.description) {
    const xmp = path => JSON.parse(tool(['-j', '-G1', '-s', '-a', '-XMP:all', path]).toString())[0];
    const old = xmp(source), firstXmp = xmp(firstPath), redoXmp = xmp(redoPath);
    if (firstXmp['XMP-dc:Description'] !== '珊瑚テスト' || redoXmp['XMP-dc:Description'] !== '珊瑚テスト') throw new Error('Unicode description readback failed');
    if (!old['XMP-dc:Description-fr']) throw new Error('Language-alternative fixture is missing');
    for (const key of Object.keys(old)) if (key.startsWith('XMP-') && key !== 'XMP-dc:Description' && (JSON.stringify(old[key]) !== JSON.stringify(firstXmp[key]) || JSON.stringify(old[key]) !== JSON.stringify(redoXmp[key]))) throw new Error('Unrelated XMP changed');
  }
  const [before, firstFingerprint, redoFingerprint] = await Promise.all([fingerprint(source), fingerprint(firstPath), fingerprint(redoPath)]);
  if (item.gpsMode) {
    const gps = path => JSON.parse(tool(['-j', '-n', '-G1', '-s', '-GPS:all', path]).toString())[0];
    const originalGps = gps(source), firstGps = gps(firstPath), redoGps = gps(redoPath);
    const keys = ['GPS:GPSLatitude', 'GPS:GPSLongitude', 'GPS:GPSLatitudeRef', 'GPS:GPSLongitudeRef', 'GPS:GPSImgDirection', 'GPS:GPSImgDirectionRef'];
    if (item.gpsMode === 'keep' && keys.some(key => originalGps[key] !== firstGps[key] || originalGps[key] !== redoGps[key])) throw new Error('GPS keep did not preserve coordinates and direction');
    if (item.gpsMode === 'replace' && [firstGps, redoGps].some(value => value['GPS:GPSLatitude'] !== 0 || value['GPS:GPSLongitude'] !== 114 || value['GPS:GPSLatitudeRef'] !== 'N' || value['GPS:GPSLongitudeRef'] !== 'E' || value['GPS:GPSImgDirection'] !== originalGps['GPS:GPSImgDirection'] || value['GPS:GPSImgDirectionRef'] !== originalGps['GPS:GPSImgDirectionRef'])) throw new Error('GPS replacement or camera direction readback failed');
    if (item.gpsMode === 'south' && [firstGps, redoGps].some(value => value['GPS:GPSLatitude'] !== 22.3 || value['GPS:GPSLongitude'] !== 114.125 || value['GPS:GPSLatitudeRef'] !== 'S' || value['GPS:GPSLongitudeRef'] !== 'W' || value['GPS:GPSImgDirection'] !== originalGps['GPS:GPSImgDirection'] || value['GPS:GPSImgDirectionRef'] !== originalGps['GPS:GPSImgDirectionRef'])) throw new Error('Southern/western GPS replacement readback failed');
    if (item.gpsMode === 'decimal' && [firstGps, redoGps].some(value => !Number.isFinite(value['GPS:GPSLatitude']) || !Number.isFinite(value['GPS:GPSLongitude']) || Math.abs(value['GPS:GPSLatitude'] - 22.123456789) > 1e-7 || Math.abs(value['GPS:GPSLongitude'] - 114.987654321) > 1e-7 || value['GPS:GPSLatitudeRef'] !== 'N' || value['GPS:GPSLongitudeRef'] !== 'W' || value['GPS:GPSImgDirection'] !== originalGps['GPS:GPSImgDirection'] || value['GPS:GPSImgDirectionRef'] !== originalGps['GPS:GPSImgDirectionRef'])) throw new Error('Fractional GPS replacement readback failed');
  }
  const icc = path => tool(['-b', '-ICC_Profile', path]);
  const profile = icc(source);
  if (!profile.length || !profile.equals(icc(firstPath)) || !profile.equals(icc(redoPath)) || before.trailerLength < 1 || [firstFingerprint, redoFingerprint].some(value => value.sha256 !== before.sha256 || value.trailerLength !== before.trailerLength || value.trailerSha256 !== before.trailerSha256)) throw new Error(`${item.mode}: image, ICC, or trailer changed`);
  console.log(`Synthetic timezone ${item.mode}: offsets, rerun, provenance and preservation passed`);
}
