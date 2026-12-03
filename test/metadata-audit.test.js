import { test } from 'node:test';
import { strict as assert } from 'node:assert';
import { auditMetadata } from '../src/metadata-audit.js';

test('metadata audit accepts only planned edits and verified preview relocation', () => {
  const before = { 'ExifIFD:DateTimeOriginal': 'old', 'GPS:GPSLatitude': 1, 'IFD1:ThumbnailOffset': 100, 'Olympus:PreviewImageStart': 200, 'XMP-xmpMM:PreservedFileName': 'third-party', 'XMP-dc:Description-fr': 'bonjour', 'System:FileModifyDate': 'old' };
  const after = { ...before, 'ExifIFD:DateTimeOriginal': 'new', 'GPS:GPSLatitude': 2, 'IFD1:ThumbnailOffset': 120, 'Olympus:PreviewImageStart': 220, 'XMP-pme:OriginalCaptureTime': 'old', 'XMP-pme:LastAppliedJobId': 'job', 'System:FileModifyDate': 'new' };
  const result = auditMetadata(before, after, { captureTime: true, gpsMode: 'replace', verifiedBinary: { ThumbnailImage: true, PreviewImage: true } });
  assert.equal(result.unexpected.length, 0);
  assert.deepEqual(result.relocated.map(item => item.key), ['IFD1:ThumbnailOffset', 'Olympus:PreviewImageStart']);
  assert.ok(result.planned.some(item => item.key === 'XMP-pme:OriginalCaptureTime'));
  assert.equal(auditMetadata(before, after, { captureTime: true, gpsMode: 'replace' }).unexpected.length, 2);
});

test('metadata audit flags removed fields, overwritten baseline and unrelated GPS/XMP', () => {
  const before = { 'XMP-pme:OriginalCaptureTime': 'baseline', 'XMP-xmpMM:PreservedFileName': 'third-party', 'XMP-dc:Description-fr': 'bonjour', 'GPS:GPSImgDirection': 45, 'ExifIFD:CreateDate': 'old' };
  const after = { 'XMP-pme:OriginalCaptureTime': 'changed', 'XMP-xmpMM:PreservedFileName': 'overwritten', 'XMP-dc:Description-fr': 'lost', 'GPS:GPSImgDirection': 90 };
  const result = auditMetadata(before, after, { captureTime: true, gpsMode: 'replace', description: true });
  assert.equal(result.unexpected.length, 5);
  assert.ok(result.unexpected.some(item => item.key === 'ExifIFD:CreateDate' && item.change === 'removed'));
});

test('metadata audit does not accept invented capture fields or repaired partial provenance', () => {
  const before = { 'ExifIFD:DateTimeOriginal': 'old', 'XMP-pme:ProvenanceVersion': '1', 'XMP-xmpMM:PreservedFileName': '' };
  const after = { ...before, 'ExifIFD:DateTimeOriginal': 'new', 'ExifIFD:CreateDate': 'invented', 'ExifIFD:OffsetTimeOriginal': '+08:00', 'ExifIFD:OffsetTimeDigitized': '+08:00', 'XMP-pme:OriginalCaptureTime': 'invented', 'XMP-xmpMM:PreservedFileName': 'original.jpg' };
  const result = auditMetadata(before, after, { captureTime: true });
  assert.deepEqual(result.unexpected.map(item => item.key), ['ExifIFD:CreateDate', 'ExifIFD:OffsetTimeDigitized', 'XMP-pme:OriginalCaptureTime']);
  assert.ok(result.planned.some(item => item.key === 'ExifIFD:OffsetTimeOriginal'));
  assert.ok(result.planned.some(item => item.key === 'XMP-xmpMM:PreservedFileName'));
});

test('audit permits only newly added dimensions that match independently verified JPEG frame values', () => {
  const before = { 'IFD0:ImageWidth': 100 };
  const after = { 'IFD0:ImageWidth': 101, 'IFD0:ImageHeight': 200 };
  const result = auditMetadata(before, after, { addedFrameDimensions: { width: 101, height: 200 } });
  assert.deepEqual(result.planned, [{ key: 'IFD0:ImageHeight', change: 'added' }]);
  assert.deepEqual(result.unexpected, [{ key: 'IFD0:ImageWidth', change: 'changed' }]);
  assert.equal(auditMetadata({}, { 'IFD0:ImageWidth': 99 }, { addedFrameDimensions: { width: 100 } }).unexpected.length, 1);
  assert.equal(auditMetadata({}, { 'IFD0:ImageWidth': 100 }).unexpected.length, 1);
});
