import assert from 'node:assert/strict';
import test from 'node:test';
import { draftRequest } from '../src/draft-request.js';
import { createReviewSnapshot } from '../src/review-snapshot.js';
import { assignedCaptureTime, lockChangedSessionClockSources, restoreSessionClockOverrides, setSessionClockOverride } from '../src/session-clock.js';
import { sessionKey } from '../src/session-identity.js';

const first = { origin: { sourceType: 'manual', recordId: 'one' }, start: { localWallTime: '2026-01-02T08:00:00' } };
const second = { origin: { sourceType: 'manual', recordId: 'two' }, start: { localWallTime: '2026-01-02T13:00:00' } };
const baseline = '2026-01-01T23:59:50.123456789';

test('session residual replaces the batch residual after alignment and reaches the native draft', () => {
  const overrides = setSessionClockOverride({}, second, '-20');
  const correctedFor = session => assignedCaptureTime(baseline, 1, 5, sessionKey(session), overrides).corrected;
  assert.equal(correctedFor(first), '2026-01-02T23:59:45.123456789');
  assert.equal(correctedFor(second), '2026-01-03T00:00:10.123456789');
  const items = [first, second].map((session, index) => ({
    session,
    corrected: correctedFor(session),
    photo: { uri: `content://example/${index}`, name: `${index}.jpg`, size: 120, modified: 1, captureTime: '2026:01:01 23:59:50', subseconds: '123456789' },
    siteZone: 'Asia/Singapore', zoneConfirmed: true,
    zoneResolution: { status: 'unique', candidates: [{ offsetMinutes: 480 }] },
  }));
  const snapshot = createReviewSnapshot(items, 'keep');
  const checked = { state: 'original bytes fingerprinted', sha256: 'a'.repeat(64) };
  const requests = snapshot.files.map(file => draftRequest(file, checked));
  assert.deepEqual(requests.map(request => request.cameraErrorSeconds), [5 - 86400, -20 - 86400]);
  assert.deepEqual(requests.map(request => request.expectedCorrected), ['2026:01:02 23:59:45', '2026:01:03 00:00:10']);
  assert.ok(requests.every(request => request.subseconds === '123456789'));
});

test('zero is explicit, blank restores the batch default, and invalid or unassigned times fail closed', () => {
  const key = sessionKey(first);
  for (const value of ['abc', '1.25', '1e1', '0x2', ' ', '+', '9007199254740993', '9007199254740991']) {
    const overrides = setSessionClockOverride({}, first, value);
    assert.equal(assignedCaptureTime(baseline, 0, 60, key, overrides).corrected, null, value);
  }
  const zero = setSessionClockOverride({}, first, '0');
  assert.equal(assignedCaptureTime(baseline, 0, 60, key, zero).corrected, baseline);
  assert.equal(assignedCaptureTime(baseline, 0, 60, '', zero).corrected, null);
  assert.equal(assignedCaptureTime(baseline, 0, null, key, zero).corrected, null);
  assert.equal(assignedCaptureTime(baseline, 0, 60, key, setSessionClockOverride(zero, first, '')).corrected, '2026-01-01T23:58:50.123456789');
});

test('saved overrides are scoped to current session identity and start, with invalid saved values retained as errors', () => {
  const overrides = setSessionClockOverride(setSessionClockOverride({}, first, '+5'), second, '-8');
  assert.deepEqual(restoreSessionClockOverrides(JSON.parse(JSON.stringify(overrides)), [first, second]), overrides);
  assert.deepEqual(restoreSessionClockOverrides(overrides, [{ ...first, start: second.start }]), {});
  assert.deepEqual(restoreSessionClockOverrides(undefined, [first]), {});
  const damaged = restoreSessionClockOverrides({ [sessionKey(first)]: { ...overrides[sessionKey(first)], value: null } }, [first]);
  assert.equal(assignedCaptureTime(baseline, 0, 60, sessionKey(first), damaged).corrected, null);
});

test('new, unreadable and changed sources start unassigned on rescan with saved overrides', () => {
  const overrides = setSessionClockOverride({}, first, '20');
  const sources = ['unchanged', 'changed', 'unreadable', 'unknown'].map(uri => ({ uri, size: 10, modified: 1 }));
  sources[3].modified = undefined;
  const photos = [sources[0], { ...sources[1], modified: 2 }, { ...sources[2], metadataStatus: 'unreadable' }, sources[3], { uri: 'new', size: 10, modified: 1 }];
  const locked = new Set(['previous lock']);
  lockChangedSessionClockSources({ sources }, photos, overrides, locked);
  assert.deepEqual([...locked], ['previous lock', 'changed', 'unreadable', 'unknown', 'new']);
});
