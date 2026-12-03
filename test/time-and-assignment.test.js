import { test } from 'node:test';
import assert from 'node:assert/strict';
import { correctCameraTime, suggestAssignment, assignmentForPhoto, exifWallTime, wallTimeNanoseconds, suggestWallAssignment } from '../src/time-and-assignment.js';

test('camera error is subtracted from the original wall time, preserving fractions', () => {
  assert.equal(correctCameraTime('2024-03-01T00:00:05.123456', 10), '2024-02-29T23:59:55.123456');
  assert.equal(correctCameraTime('2024-01-01T00:00:00', -172800), '2024-01-03T00:00:00');
  // Camera wall-clock arithmetic is independent of the host's DST rules.
  assert.equal(correctCameraTime('2024-03-10T02:30:00', 3600), '2024-03-10T01:30:00');
  assert.throws(() => correctCameraTime('2024-02-30T12:00:00', 0));
  assert.throws(() => correctCameraTime('2024-01-01T00:00:00Z', 0));
});

test('EXIF wall time does not fall back to file modification time', () => {
  assert.equal(exifWallTime('2024:03:01 01:02:03'), '2024-03-01T01:02:03');
  assert.equal(exifWallTime('2024:03:01 01:02:03', '123456'), '2024-03-01T01:02:03.123456');
  assert.equal(exifWallTime('2024:03:01 01:02:03', 'bad'), null);
  assert.equal(exifWallTime('2024:02:30 01:02:03'), null);
  assert.equal(exifWallTime(null), null);
});

test('assignment prefers unpadded windows and flags overlap', () => {
  const sessions = [{ id: 'a', start: 100, end: 200 }, { id: 'b', start: 210, end: 300 }];
  assert.deepEqual(suggestAssignment(190, sessions, 50), { status: 'suggested', sessionId: 'a' });
  assert.deepEqual(suggestAssignment(205, sessions, 50), { status: 'ambiguous', candidates: ['a', 'b'] });
  assert.deepEqual(suggestAssignment(500, sessions, 50), { status: 'unassigned' });
  assert.equal(suggestAssignment(150, [...sessions, { id: 'c', start: 140, end: 160 }], 50).status, 'ambiguous');
  assert.deepEqual(assignmentForPhoto({ correctedTimeMs: 190, manualAssignment: null }, sessions, 50), { status: 'manual', sessionId: null });
  assert.deepEqual(assignmentForPhoto({ correctedTimeMs: 290, manualAssignment: 'a' }, sessions, 50), { status: 'manual', sessionId: 'a' });
});

test('sub-millisecond wall times do not round across a matching boundary', () => {
  const startNs = wallTimeNanoseconds('2024-01-01T10:00:00');
  const endNs = wallTimeNanoseconds('2024-01-01T10:30:00');
  const sessions = [{ id: 'dive', startNs, endNs }];
  assert.equal(suggestWallAssignment('2024-01-01T10:30:00.000000001', sessions, 0).status, 'unassigned');
  assert.equal(suggestWallAssignment('2024-01-01T10:30:00', sessions, 0).sessionId, 'dive');
});
