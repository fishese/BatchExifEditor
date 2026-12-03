// Read-only host audit. Never invokes Android, a writer, or an arbitrary sample path.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { auditMetadata } from '../src/metadata-audit.js';
import { fingerprint } from '../src/jpeg-fingerprint.js';
import { jpegFrameDimensions } from '../src/jpeg-frame-dimensions.js';

export const fixture = resolve('android/app/src/androidTest/assets/synthetic-preservation.jpg');
export function evidencePaths(id, mode) {
  if (!/^[a-f0-9]{32}$/.test(id || '') || !['keep', 'replace'].includes(mode)) throw new Error('Expected 32 lowercase hex ID and keep|replace');
  const root = resolve('.tools/preservation-audit', id);
  return ['before', 'after'].map(phase => resolve(root, `pme-preservation-${mode}-${phase}-${id}.jpg`));
}
export function readInventory(tool, path, run = execFileSync) {
  const raw = String(run(tool, ['-config', 'android-spike/app/src/main/assets/pme-exiftool.config',
    '-json', '-n', '-a', '-G1', '-s', '-u', '-ee', '-api', 'RequestAll=3', '-Warning', '-Error', '-all', path],
  { timeout: 30000, maxBuffer: 4 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe'] }));
  // JSON.parse otherwise silently drops duplicate ExifTool group/tag keys.
  const keys = [...raw.matchAll(/^\s*"([^"\r\n]+)"\s*:/gm)].map(match => match[1]);
  assert.equal(new Set(keys).size, keys.length, 'Ambiguous duplicate metadata keys');
  const records = JSON.parse(raw);
  assert.equal(records.length, 1, 'Expected one metadata inventory');
  const inventory = records[0];
  assert.ok(!Object.keys(inventory).some(key => /(?:^|:)(?:Warning|Error)(?:$|[ :])/i.test(key)), 'ExifTool diagnostic requires review');
  return inventory;
}
export function checkInventory(before, after, mode, dimensions, verifiedBinary) {
  assert.ok(['keep', 'replace'].includes(mode));
  for (const name of ['DateTimeOriginal', 'CreateDate']) {
    assert.equal(before[`ExifIFD:${name}`], '2026:02:24 00:00:05');
    assert.equal(after[`ExifIFD:${name}`], '2026:02:23 23:59:55');
  }
  for (const name of ['OffsetTimeOriginal', 'OffsetTimeDigitized']) {
    assert.equal(before[`ExifIFD:${name}`], '+08:00');
    assert.equal(after[`ExifIFD:${name}`], '+08:00');
  }
  for (const name of ['SubSecTimeOriginal', 'SubSecTimeDigitized']) {
    assert.equal(String(before[`ExifIFD:${name}`]), '123');
    assert.equal(String(after[`ExifIFD:${name}`]), '123');
  }
  assert.equal(before['IFD0:Orientation'], 6); assert.equal(after['IFD0:Orientation'], 6);
  assert.equal(after['XMP-dc:Description'], '珊瑚 🐢');
  const expected = {
    ProvenanceVersion: '1', OriginalCaptureTimeStatus: 'present', OriginalOffsetTimeStatus: 'present', OriginalSubsecondsStatus: 'present',
    OriginalCaptureTime: '2026:02:24 00:00:05', OriginalFileName: 'synthetic.jpg',
    InitialJobId: 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', LastAppliedJobId: 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
    LastAppliedCaptureTime: '2026:02:23 23:59:55', LastAppliedZone: 'Asia/Singapore',
    LastAppliedOffsetTime: '+08:00', OriginalOffsetTime: '+08:00', OriginalSubseconds: '123',
  };
  for (const [key, value] of Object.entries(expected)) assert.equal(String(after[`XMP-pme:${key}`]), value, key);
  const latitude = mode === 'replace' ? 12.345678 : 1.25, longitude = mode === 'replace' ? 45.123456 : 103.75;
  assert.ok(Math.abs(Math.abs(after['GPS:GPSLatitude']) - latitude) < 1e-7);
  assert.ok(Math.abs(Math.abs(after['GPS:GPSLongitude']) - longitude) < 1e-7);
  assert.equal(after['GPS:GPSLatitudeRef'], mode === 'replace' ? 'S' : 'N');
  assert.equal(after['GPS:GPSLongitudeRef'], mode === 'replace' ? 'W' : 'E');
  assert.equal(before['GPS:GPSImgDirection'], 90); assert.equal(after['GPS:GPSImgDirection'], 90);
  assert.equal(after['GPS:GPSImgDirectionRef'], 'T');
  const result = auditMetadata(before, after, { captureTime: true, description: true, gpsMode: mode,
    addedFrameDimensions: dimensions, verifiedBinary });
  assert.deepEqual(result.unexpected, [], 'Unrelated metadata changed');
  return result;
}
export async function audit(id, mode, tool, run = execFileSync) {
  if (!tool) throw new Error('Set EXIFTOOL to an existing local executable');
  const [beforePath, afterPath] = evidencePaths(id, mode);
  const [source, before, after] = await Promise.all([readFile(fixture), readFile(beforePath), readFile(afterPath)]);
  for (const bytes of [source, before, after]) assert.ok(bytes.length < 65536, 'Bounded synthetic copies only');
  assert.deepEqual(before, source, 'Before bytes must exactly equal repository synthetic asset');
  assert.notDeepEqual(before, after, 'Expected an edited draft');
  const images = await Promise.all([fingerprint(beforePath), fingerprint(afterPath)]);
  assert.deepEqual(images[1], images[0], 'Coded image or trailer changed');
  assert.ok(images[0].trailerLength > 0);
  const inventories = [readInventory(tool, beforePath, run), readInventory(tool, afterPath, run)];
  const verifiedBinary = {};
  for (const tag of ['ICC_Profile', 'ThumbnailImage']) {
    const values = [beforePath, afterPath].map(path => Buffer.from(run(tool, ['-b', `-${tag}`, path],
      { timeout: 30000, maxBuffer: 65536, stdio: ['ignore', 'pipe', 'pipe'] })));
    assert.ok(values[0].length > 0, `Missing baseline ${tag}`);
    assert.deepEqual(values[1], values[0], `${tag} bytes changed`);
    verifiedBinary[tag] = true;
  }
  return checkInventory(...inventories, mode, jpegFrameDimensions(before), verifiedBinary);
}
if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const [id, mode, ...extra] = process.argv.slice(2);
  if (extra.length) throw new Error('Usage: node scripts/audit-synthetic-preservation.js <id> keep|replace');
  audit(id, mode, process.env.EXIFTOOL).then(() => console.log(`Synthetic ${mode} preservation audit passed`))
    .catch(error => { console.error(error.message); process.exitCode = 1; });
}
