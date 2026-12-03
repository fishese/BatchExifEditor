import { test } from 'node:test';
import assert from 'node:assert/strict';
import { importDiveFrame, appendUniqueSessions } from '../src/diveframe.js';

test('normalizes a synthetic DiveFrame v1 export without guessing timezone', () => {
  const data = { format: 'diveframe.photo-metadata', version: 1, dives: [{ id: 'one', merged_member_ids: ['a', 'b'], start: { basis: 'local_unverified', local: '2024-01-01T12:00:00', utc: null, utc_offset_minutes: null }, duration_seconds: 60, site: { name: '海', gps: { latitude: 0, longitude: 0 } }, buddies: null, description: '珊瑚' }] };
  const [session] = importDiveFrame(JSON.stringify(data), 'import-1');
  assert.equal(session.start.confirmationState, 'unconfirmed');
  assert.equal(session.start.instantUTC, null);
  assert.deepEqual(session.gps, { latitude: 0, longitude: 0, source: null });
  assert.equal(session.buddies, null);
  assert.deepEqual(session.sourceRecord.merged_member_ids, ['a', 'b']);
  const localEdit = { ...session, description: 'local edit' };
  const merged = appendUniqueSessions([localEdit], [session]);
  assert.equal(merged.duplicates.length, 1);
  assert.equal(merged.sessions[0].description, 'local edit');
  assert.throws(() => importDiveFrame(JSON.stringify({ ...data, version: 2 }), 'x'));
  assert.throws(() => importDiveFrame(JSON.stringify({ ...data, dives: [data.dives[0], data.dives[0]] }), 'x'));
});

test('recognizes other v1 time bases and preserves unknown start without guessing', () => {
  const data = { format: 'diveframe.photo-metadata', version: 1, dives: [
    { id: 'a', start: { basis: 'utc', utc: '2024-01-01T00:00:00Z', local: null }, buddies: null },
    { id: 'b', start: { basis: 'offset_aware', local: '2024-01-01T08:00:00', utc: '2024-01-01T00:00:00Z', utc_offset_minutes: 480 }, buddies: [] },
    { id: 'c', start: { basis: 'unknown' } },
    { id: 'd', start: null },
  ] };
  const sessions = importDiveFrame(JSON.stringify(data), 'fixture');
  assert.deepEqual(sessions.map(session => session.start.basis), ['utc', 'offset_aware', 'unknown', 'unknown']);
  assert.equal(sessions[0].start.localWallTime, null);
  assert.equal(sessions[1].start.explicitOffsetMinutes, 480);
  assert.equal(sessions[3].start.instantUTC, null);
});
