import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { evidencePaths, fixture, readInventory, checkInventory } from '../scripts/audit-synthetic-preservation.js';
import { fingerprint } from '../src/jpeg-fingerprint.js';

test('rich fixture has a bounded EXIF thumbnail, ICC and nonempty trailer', async () => {
  const bytes = await readFile(fixture);
  assert.ok(bytes.length < 65536);
  assert.equal(bytes.subarray(6, 12).toString('ascii'), 'Exif\0\0');
  const tiff = bytes.subarray(12, 4 + bytes.readUInt16BE(4));
  assert.equal(tiff.subarray(0, 4).toString('hex'), '49492a00');
  const root = tiff.readUInt32LE(4), count = tiff.readUInt16LE(root);
  const thumbnail = tiff.readUInt32LE(root + 2 + count * 12);
  const tags = new Map();
  for (let index = 0; index < tiff.readUInt16LE(thumbnail); index++) {
    const start = thumbnail + 2 + 12 * index;
    tags.set(tiff.readUInt16LE(start), tiff.readUInt32LE(start + 8));
  }
  assert.equal(tags.get(0x0103), 6);
  const embedded = tiff.subarray(tags.get(0x0201), tags.get(0x0201) + tags.get(0x0202));
  assert.deepEqual(embedded, await readFile(new URL('./fixtures/synthetic-baseline.jpg', import.meta.url)));
  const icc = bytes.indexOf(Buffer.from('ICC_PROFILE\0'));
  assert.ok(icc > 0);
  assert.equal(bytes.subarray(icc + 14 + 36, icc + 14 + 40).toString('ascii'), 'acsp');
  assert.ok((await fingerprint(fixture)).trailerLength > 16);
});

test('audit paths are limited to fresh synthetic IDs and explicit GPS policy', () => {
  for (const id of [undefined, '../photo', 'A'.repeat(32)]) assert.throws(() => evidencePaths(id, 'keep'));
  assert.throws(() => evidencePaths('a'.repeat(32), 'delete'));
  assert.ok(evidencePaths('a'.repeat(32), 'replace').every(path => path.includes('preservation-audit')));
});

test('independent inventories reject diagnostics and duplicate JSON keys', () => {
  for (const json of ['[{"ExifTool:Warning":"invalid pointer"}]', '[{"ExifTool:Error":"bad JPEG"}]',
    '[{\n "IFD0:Orientation": 6,\n "IFD0:Orientation": 1\n}]']) {
    assert.throws(() => readInventory('tool', 'synthetic.jpg', () => json));
  }
  assert.deepEqual(readInventory('tool', 'synthetic.jpg', () => '[{"IFD0:Orientation":6}]'), { 'IFD0:Orientation': 6 });
});

function inventories(mode) {
  const before = { 'IFD0:Orientation': 6, 'GPS:GPSLatitude': 1.25, 'GPS:GPSLongitude': 103.75,
    'GPS:GPSLatitudeRef': 'N', 'GPS:GPSLongitudeRef': 'E', 'GPS:GPSImgDirection': 90, 'GPS:GPSImgDirectionRef': 'T',
    'IFD1:ThumbnailOffset': 500, 'ICC-header:ProfileDescription': 'Synthetic sRGB' };
  for (const key of ['DateTimeOriginal', 'CreateDate']) before[`ExifIFD:${key}`] = '2026:02:24 00:00:05';
  for (const key of ['OffsetTimeOriginal', 'OffsetTimeDigitized']) before[`ExifIFD:${key}`] = '+08:00';
  for (const key of ['SubSecTimeOriginal', 'SubSecTimeDigitized']) before[`ExifIFD:${key}`] = 123;
  const after = { ...before, 'ExifIFD:DateTimeOriginal': '2026:02:23 23:59:55', 'ExifIFD:CreateDate': '2026:02:23 23:59:55',
    'XMP-dc:Description': '珊瑚 🐢', 'XMP-pme:OriginalCaptureTime': '2026:02:24 00:00:05',
    'XMP-pme:OriginalFileName': 'synthetic.jpg', 'XMP-pme:InitialJobId': 'b'.repeat(32), 'XMP-pme:LastAppliedJobId': 'b'.repeat(32),
    'XMP-pme:LastAppliedCaptureTime': '2026:02:23 23:59:55', 'XMP-pme:LastAppliedZone': 'Asia/Singapore',
    'XMP-pme:LastAppliedOffsetTime': '+08:00', 'XMP-pme:OriginalOffsetTime': '+08:00', 'XMP-pme:OriginalSubseconds': '123',
    'XMP-pme:ProvenanceVersion': '1', 'XMP-pme:OriginalCaptureTimeStatus': 'present',
    'XMP-pme:OriginalOffsetTimeStatus': 'present', 'XMP-pme:OriginalSubsecondsStatus': 'present' };
  if (mode === 'replace') Object.assign(after, { 'GPS:GPSLatitude': -12.345678, 'GPS:GPSLongitude': -45.123456,
    'GPS:GPSLatitudeRef': 'S', 'GPS:GPSLongitudeRef': 'W' });
  return [before, after];
}

test('both GPS policies reject unrelated changes and unverified thumbnail relocation', () => {
  for (const mode of ['keep', 'replace']) {
    const [before, after] = inventories(mode);
    checkInventory(before, after, mode, {});
    for (const [key, value] of [['IFD0:Orientation', 1], ['ICC-header:ProfileDescription', 'changed'],
      ['GPS:GPSImgDirection', 91], ['XMP-pme:OriginalCaptureTime', 'wrong'], ['IFD1:ThumbnailOffset', 600]]) {
      assert.throws(() => checkInventory(before, { ...after, [key]: value }, mode, {}), key);
    }
    checkInventory(before, { ...after, 'IFD1:ThumbnailOffset': 600 }, mode, {}, { ThumbnailImage: true });
  }
});
