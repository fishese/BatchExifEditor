import { test } from 'node:test';
import { strict as assert } from 'node:assert';
import { effectiveSessionZone, sessionZoneContext } from '../src/session-zones.js';
import { sessionWallTime } from '../src/session-time.js';

test('individual timezone suggestions do not inherit batch confirmation', () => {
  const session = { start: { basis: 'utc', instantUTC: '2024-01-01T00:00:00Z' } };
  const batch = { zone: 'Asia/Hong_Kong', confirmed: true };
  assert.deepEqual(effectiveSessionZone(session, '', null, batch), { zone: 'Asia/Hong_Kong', confirmed: true, source: 'batch' });
  assert.deepEqual(effectiveSessionZone(session, 'America/Los_Angeles', null, batch), { zone: 'America/Los_Angeles', confirmed: false, source: 'session' });
  const confirmation = { zone: 'America/Los_Angeles', context: sessionZoneContext(session) };
  assert.equal(effectiveSessionZone(session, confirmation.zone, confirmation, batch).confirmed, true);
  assert.equal(effectiveSessionZone({ start: { ...session.start, instantUTC: '2024-01-02T00:00:00Z' } }, confirmation.zone, confirmation, batch).confirmed, false);
  assert.equal(effectiveSessionZone({ ...session, site: 'different location' }, confirmation.zone, confirmation, batch).confirmed, false);
  assert.equal(effectiveSessionZone(session, 'Europe/Paris', confirmation, batch).confirmed, false);
  assert.equal(effectiveSessionZone(session, confirmation.zone, { ...confirmation, revision: 'old' }, { ...batch, revision: 'new' }).confirmed, false);
});

test('different confirmed session zones resolve the same UTC time to different local windows', () => {
  const start = { basis: 'utc', instantUTC: '2024-01-01T00:00:00Z' };
  const first = { start, site: 'First' }, second = { start, site: 'Second' };
  const batch = { zone: '', confirmed: false, revision: 'batch-1' };
  const confirmation = (session, zone) => ({ zone, context: sessionZoneContext(session), revision: batch.revision });
  const hk = effectiveSessionZone(first, 'Asia/Hong_Kong', confirmation(first, 'Asia/Hong_Kong'), batch);
  const la = effectiveSessionZone(second, 'America/Los_Angeles', confirmation(second, 'America/Los_Angeles'), batch);
  assert.equal(sessionWallTime(start, { zone: hk.zone, zoneConfirmed: hk.confirmed }), '2024-01-01T08:00:00');
  assert.equal(sessionWallTime(start, { zone: la.zone, zoneConfirmed: la.confirmed }), '2023-12-31T16:00:00');
  assert.equal(sessionWallTime(start, { zone: la.zone, zoneConfirmed: effectiveSessionZone(second, la.zone, null, batch).confirmed }), null);
});
