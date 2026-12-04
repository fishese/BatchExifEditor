import test from 'node:test';
import assert from 'node:assert/strict';
import {
  alignPhotoToDiveStart,
  computeDiveStartAlignments,
  diveRelativeOffsetSeconds,
  diveStartWallTime,
} from '../src/dive-time-alignment.js';

test('aligns a dive photo set relative to the earliest photo matching the dive start time', () => {
  const diveStart = '2025-12-03T10:00:00';
  const photos = [
    { sessionId: 'dive-1', baseline: '2010-01-01T13:00:00' },
    { sessionId: 'dive-1', baseline: '2010-01-01T13:22:00' },
    { sessionId: 'dive-1', baseline: '2010-01-01T14:02:00' },
  ];
  const alignments = computeDiveStartAlignments(photos, new Map([['dive-1', diveStart]]));
  const alignment = alignments.get('dive-1');
  assert.ok(alignment);
  assert.deepEqual(
    photos.map(p => alignPhotoToDiveStart(p.baseline, alignment)),
    ['2025-12-03T10:00:00', '2025-12-03T10:22:00', '2025-12-03T11:02:00'],
  );
});

test('preserves fractional subseconds and handles out-of-order photo arrays across multiple dives', () => {
  const photos = [
    { sessionId: 'dive-1', baseline: '2010-01-01T13:22:00.456' },
    { sessionId: 'dive-1', baseline: '2010-01-01T13:00:00.123' },
    { sessionId: 'dive-2', baseline: '2010-01-01T16:15:30.789' },
    { sessionId: 'dive-2', baseline: '2010-01-01T16:05:30' },
    { sessionId: 'dive-2', baseline: null },
  ];
  const starts = new Map([
    ['dive-1', '2025-12-03T10:00:00'],
    ['dive-2', '2025-12-03T13:30:00'],
  ]);
  const alignments = computeDiveStartAlignments(photos, starts);
  assert.equal(alignPhotoToDiveStart('2010-01-01T13:00:00.123', alignments.get('dive-1')), '2025-12-03T10:00:00.123');
  assert.equal(alignPhotoToDiveStart('2010-01-01T13:22:00.456', alignments.get('dive-1')), '2025-12-03T10:22:00.456');
  assert.equal(alignPhotoToDiveStart('2010-01-01T16:05:30', alignments.get('dive-2')), '2025-12-03T13:30:00');
  assert.equal(alignPhotoToDiveStart('2010-01-01T16:15:30.789', alignments.get('dive-2')), '2025-12-03T13:40:00.789');
  // Optional extra manual error nudges cleanly on top.
  assert.equal(alignPhotoToDiveStart('2010-01-01T13:00:00', alignments.get('dive-1'), -60), '2025-12-03T10:01:00');
});

test('resolves UTC dive start times in the selected dive site timezone or device default', () => {
  const utcSession = { start: { basis: 'utc', instantUTC: '2025-07-14T03:59:00Z' } };
  assert.equal(diveStartWallTime(utcSession, 'Indian/Maldives', 'Asia/Hong_Kong'), '2025-07-14T08:59:00');
  assert.equal(diveStartWallTime(utcSession, '', 'Asia/Hong_Kong'), '2025-07-14T11:59:00');
  const localSession = { start: { basis: 'local_unverified', localWallTime: '2025-12-03T10:00' } };
  assert.equal(diveStartWallTime(localSession, 'Indian/Maldives', 'Asia/Hong_Kong'), '2025-12-03T10:00:00');
  assert.equal(diveRelativeOffsetSeconds('invalid', '2025-12-03T10:00:00'), null);
});
