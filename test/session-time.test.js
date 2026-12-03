import { test } from 'node:test';
import assert from 'node:assert/strict';
import { sessionWallTime } from '../src/session-time.js';

test('time bases require the appropriate confirmation and never guess a zone', () => {
  const local = { basis: 'local_unverified', localWallTime: '2024-01-01T09:00:00' };
  assert.equal(sessionWallTime(local), null);
  assert.equal(sessionWallTime(local, { localConfirmed: true }), local.localWallTime);
  const utc = { basis: 'utc', instantUTC: '2024-03-10T10:30:00Z' };
  assert.equal(sessionWallTime(utc, { zone: 'America/Los_Angeles' }), null);
  assert.equal(sessionWallTime(utc, { zone: 'America/Los_Angeles', zoneConfirmed: true }), '2024-03-10T03:30:00');
  assert.equal(sessionWallTime({ ...utc, instantUTC: '2024-03-10T10:30:00.123456Z' }, { zone: 'America/Los_Angeles', zoneConfirmed: true }), '2024-03-10T03:30:00.123456');
  assert.equal(sessionWallTime({ ...utc, instantUTC: '2024-02-30T10:30:00Z' }, { zone: 'America/Los_Angeles', zoneConfirmed: true }), null);
  assert.equal(sessionWallTime(utc, { zone: 'invalid', zoneConfirmed: true }), null);
  const offset = { basis: 'offset_aware', localWallTime: '2024-01-01T09:00:00', explicitOffsetMinutes: 480, instantUTC: '2024-01-01T01:00:00Z' };
  assert.equal(sessionWallTime(offset), offset.localWallTime);
  assert.equal(sessionWallTime({ ...offset, instantUTC: '2024-01-01T02:00:00Z' }), null);
  assert.equal(sessionWallTime({ ...offset, localWallTime: '2024-01-01T09:00:00.123456789', instantUTC: '2024-01-01T01:00:00.123456789Z' }), '2024-01-01T09:00:00.123456789');
  assert.equal(sessionWallTime({ ...offset, localWallTime: '2024-01-01T09:00:00.123456789', instantUTC: '2024-01-01T01:00:00.123456788Z' }), null);
  assert.equal(sessionWallTime({ ...offset, localWallTime: '2024-01-01T09:00:00.000000001', instantUTC: '2024-01-01T01:00:00.000000002Z' }), null);
  assert.equal(sessionWallTime({ basis: 'unknown' }, { localConfirmed: true }), null);
});
