import test from 'node:test';
import assert from 'node:assert/strict';
import { draftRequest } from '../src/draft-request.js';

const checked = { state: 'original bytes fingerprinted', sha256: 'a'.repeat(64) };
const file = {
  status: 'needs review', source: { uri: 'content://example/photo', name: 'photo.jpg', size: 100, modified: 42 },
  currentTime: '2024:01:01 09:00:00', currentSubseconds: '123',
  estimatedTime: '2026-02-23T08:59:50.123', siteZone: 'Asia/Singapore',
  siteZoneConfirmed: true, proposedOffset: '+08:00', gpsAction: 'replace',
  proposedGps: { latitude: 0, longitude: 0 }, proposedDescription: '珊瑚',
};

test('draft request carries the exact relative-day preview and zero GPS', () => {
  const request = draftRequest(file, checked);
  assert.equal(request.expectedCorrected, '2026:02:23 08:59:50');
  assert.equal(request.original, file.currentTime);
  assert.equal(request.subseconds, '123');
  assert.equal(request.selectedOffsetMinutes, 480);
  assert.deepEqual(request.gps, { latitude: 0, longitude: 0 });
  assert.ok(request.cameraErrorSeconds < 0);
});

test('draft request rejects stale or ambiguous inputs and preserves absent descriptions', () => {
  assert.throws(() => draftRequest({ ...file, status: 'unassigned' }, checked));
  assert.throws(() => draftRequest(file, {}));
  assert.throws(() => draftRequest({ ...file, siteZoneConfirmed: false }, checked));
  assert.throws(() => draftRequest({ ...file, provenance: 'invalid' }, checked));
  assert.throws(() => draftRequest(file, checked, { status: 'possible prior edit — review' }));
  assert.throws(() => draftRequest({ ...file, originalTime: '2024-01-01T09:00:01.123' }, checked));
  assert.throws(() => draftRequest({ ...file, estimatedTime: '2026-02-23T08:59:50.124' }, checked));
  assert.equal(draftRequest({ ...file, proposedDescription: '', gpsAction: 'keep' }, checked).description, null);
});

test('draft request uses the embedded baseline for previously edited photos', () => {
  const previous = { ...file, provenance: 'detected', currentTime: '2026:02:23 08:59:55',
    reportedBaseline: '2024:01:01 09:00:00', reportedSubseconds: '123' };
  assert.equal(draftRequest(previous, checked).original, '2024:01:01 09:00:00');
});

test('draft request allows missing original EXIF capture time only when explicitly enabled', () => {
  const missingExif = { ...file, currentTime: null, currentSubseconds: null, estimatedTime: '2026-02-23T08:59:50' };
  assert.throws(() => draftRequest(missingExif, checked), /valid original capture time/);
  const allowed = draftRequest(missingExif, checked, null, { allowMissingExif: true });
  assert.equal(allowed.original, '2026:02:23 08:59:50');
  assert.equal(allowed.expectedCorrected, '2026:02:23 08:59:50');
  assert.equal(allowed.cameraErrorSeconds, 0);
  assert.equal(allowed.subseconds, null);
  assert.equal(allowed.allowMissingExif, true);
  // Malformed EXIF capture time still fails even when allowMissingExif is enabled.
  assert.throws(() => draftRequest({ ...missingExif, currentTime: 'not-a-date' }, checked, null, { allowMissingExif: true }));
});
