import { test } from 'node:test';
import assert from 'node:assert/strict';
import { getDeviceTimeZone, initialSiteZone, resolveWallTime } from '../src/timezone.js';

test('the device timezone suggestion requires a recognized named timezone', () => {
  assert.equal(getDeviceTimeZone(() => 'Asia/Singapore'), 'Asia/Singapore');
  assert.equal(getDeviceTimeZone(() => 'UTC'), 'UTC');
  for (const zone of [undefined, '', '+08:00', 'Not/AZone']) {
    assert.equal(getDeviceTimeZone(() => zone), '');
  }
  assert.equal(getDeviceTimeZone(() => { throw new Error(); }), '');
});

test('the batch site timezone defaults to the device when no saved preference is set or saved value is blank', () => {
  const deviceZone = 'Asia/Singapore';
  assert.equal(initialSiteZone(deviceZone, () => null), deviceZone);
  assert.equal(initialSiteZone(deviceZone, () => 'Asia/Tokyo'), 'Asia/Tokyo');
  assert.equal(initialSiteZone(deviceZone, () => ''), deviceZone);
  assert.equal(initialSiteZone(deviceZone, () => '   '), deviceZone);
  assert.equal(initialSiteZone('', () => null), '');
  assert.equal(initialSiteZone(deviceZone, () => { throw new Error(); }), deviceZone);
});

test('zone resolution exposes DST gaps and overlaps without guessing', () => {
  assert.equal(resolveWallTime('2024-03-10T02:30:00', 'America/Los_Angeles').status, 'gap');
  const overlap = resolveWallTime('2024-11-03T01:30:00', 'America/Los_Angeles');
  assert.equal(overlap.status, 'ambiguous');
  assert.deepEqual(overlap.candidates.map(x => x.offsetMinutes), [-420, -480]);
  const hk = resolveWallTime('2024-03-10T02:30:00', 'Asia/Hong_Kong');
  assert.equal(hk.status, 'unique');
  assert.equal(hk.candidates[0].offsetMinutes, 480);
  assert.throws(() => resolveWallTime('2024-03-10T02:30:00', 'Not/AZone'));
});
