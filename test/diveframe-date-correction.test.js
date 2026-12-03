import { test } from 'node:test';
import assert from 'node:assert/strict';
import { alignWallTime, dayShiftForDates, relativeDayShift, suggestSequenceAssignments } from '../src/relative-matching.js';
import { correctCameraTime, wallTimeNanoseconds } from '../src/time-and-assignment.js';
import { draftRequest } from '../src/draft-request.js';

const checked = { state: 'original bytes fingerprinted', sha256: 'a'.repeat(64) };
const dive = (id, wall) => {
  const startNs = wallTimeNanoseconds(wall);
  return { id, wall, startNs, endNs: startNs + 3_600_000_000_000n };
};

function requestFor(original, corrected) {
  const [whole, subseconds] = original.split('.');
  return draftRequest({
    status: 'needs review', source: { uri: 'content://example/photo', name: 'photo.jpg', size: 200, modified: 42 },
    currentTime: whole.replace(/^(\d{4})-(\d{2})-(\d{2})T/, '$1:$2:$3 '), currentSubseconds: subseconds || null,
    estimatedTime: corrected, siteZone: 'Asia/Singapore', siteZoneConfirmed: true, proposedOffset: '+08:00',
    gpsAction: 'keep', proposedDescription: '',
  }, checked);
}

test('DiveFrame day alignment reaches the native draft request while preserving the photo clock', () => {
  const photos = ['2024-01-01T09:10:00.123456', '2024-01-02T09:30:00.123456'];
  const dives = [dive('first', '2026-02-23T09:00:00'), dive('second', '2026-02-24T09:00:00')];
  const shift = relativeDayShift(photos, dives.map(item => item.wall));
  const aligned = photos.map(wall => alignWallTime(wall, shift, 0));
  assert.deepEqual(aligned, ['2026-02-23T09:10:00.123456', '2026-02-24T09:30:00.123456']);
  const grouping = suggestSequenceAssignments(aligned.map((wall, index) => ({ id: String(index), wall })), dives);
  assert.equal(grouping.results.get('0').sessionId, 'first');
  assert.equal(grouping.results.get('1').sessionId, 'second');
  for (const [index, original] of photos.entries()) {
    const request = requestFor(original, aligned[index]);
    assert.equal(correctCameraTime(original, request.cameraErrorSeconds), aligned[index]);
    assert.equal(request.expectedCorrected, index ? '2026:02:24 09:30:00' : '2026:02:23 09:10:00');
    assert.equal(request.subseconds, '123456');
  }
});

test('an explicit date pair avoids an unrelated earlier photo and keeps additional clock correction separate', () => {
  const photo = '2024-01-01T09:10:00.123456789';
  const automatic = relativeDayShift(['2023-12-31T08:00:00', photo], ['2026-02-23T09:00:00']);
  const paired = dayShiftForDates('2024-01-01', '2026-02-23');
  assert.notEqual(automatic, paired);
  assert.equal(alignWallTime(photo, automatic, 0), '2026-02-24T09:10:00.123456789');
  const corrected = alignWallTime(photo, paired, 37);
  assert.equal(corrected, '2026-02-23T09:09:23.123456789');
  const request = requestFor(photo, corrected);
  assert.equal(correctCameraTime(photo, request.cameraErrorSeconds), corrected);
  assert.equal(request.expectedCorrected, '2026:02:23 09:09:23');
  assert.equal(request.subseconds, '123456789');
});
