import { test } from 'node:test';
import assert from 'node:assert/strict';
import { editSession } from '../src/session-edit.js';

test('local edits retain the original imported values and invalidate changed time context', () => {
  const original = { site: 'Old', start: { basis: 'utc', instantUTC: '2024-01-01T00:00:00Z' }, durationSeconds: 60, gps: { latitude: 1, longitude: 2 }, description: 'Original' };
  const first = editSession(original, { site: 'New', startChanged: true, localWallTime: '2024-01-01T08:00', durationSeconds: 120, gps: null, description: 'Edited' });
  assert.equal(first.sourceSnapshot.site, 'Old');
  assert.equal(first.start.basis, 'local_unverified');
  assert.equal(first.start.instantUTC, null);
  assert.equal(first.start.confirmationState, 'unconfirmed');
  const second = editSession(first, { site: 'Again', startChanged: false, durationSeconds: 120, gps: null, description: 'Edited' });
  assert.equal(second.sourceSnapshot.description, 'Original');
  assert.equal(original.site, 'Old');
});

test('valid locally entered GPS clears an imported GPS warning', () => {
  const session = { site: 'Site', start: { basis: 'unknown' }, durationSeconds: null, gps: null, gpsWarning: 'Invalid coordinates; GPS unavailable', description: '' };
  const changed = editSession(session, { site: 'Site', startChanged: false, durationSeconds: null, gps: { latitude: 0, longitude: 0 }, description: '' });
  assert.equal(changed.gpsWarning, null);
  assert.equal(session.gpsWarning, 'Invalid coordinates; GPS unavailable');
});
