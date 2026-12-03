import test from 'node:test';
import assert from 'node:assert/strict';
import { alignWallTime, dayShiftForDates, filenameTimeEstimate, matchingSessionWallTime, relativeDayShift, suggestRelativeAssignment, suggestSequenceAssignments } from '../src/relative-matching.js';
import { wallTimeNanoseconds } from '../src/time-and-assignment.js';

test('aligns first photo day to first dive day while retaining clock time and day spacing', () => {
  const photos = ['2024-01-01T09:10:00', '2024-01-02T09:30:00'];
  const dives = ['2026-02-23T09:00:00', '2026-02-24T09:00:00'];
  const shift = relativeDayShift(photos, dives);
  assert.deepEqual(photos.map(wall => alignWallTime(wall, shift, 0)), ['2026-02-23T09:10:00', '2026-02-24T09:30:00']);
  assert.equal(alignWallTime(photos[0], shift, 60), '2026-02-23T09:09:00');
  assert.equal(relativeDayShift([], dives), null);
});

test('aligns explicitly paired dates across years in either direction and preserves the capture clock', () => {
  const cameraDate = '2024-01-01';
  const diveDate = '2026-02-23';
  assert.equal(dayShiftForDates(cameraDate, diveDate), 784);
  assert.equal(dayShiftForDates(diveDate, cameraDate), -784);
  assert.equal(dayShiftForDates(diveDate, diveDate), 0);
  assert.equal(alignWallTime(`${cameraDate}T09:10:00.001234567`, dayShiftForDates(cameraDate, diveDate), 0), `${diveDate}T09:10:00.001234567`);
});

test('counts calendar days across leap days and daylight-saving transitions', () => {
  assert.equal(dayShiftForDates('2024-02-28', '2024-03-01'), 2);
  assert.equal(dayShiftForDates('2024-02-29', '2024-03-01'), 1);
  assert.equal(dayShiftForDates('2024-03-10', '2024-03-11'), 1);
  assert.equal(dayShiftForDates('2024-11-03', '2024-11-04'), 1);
});

test('explicit date pairing rejects missing, malformed and invalid calendar dates', () => {
  for (const invalid of [null, undefined, 20240229, '', '2024-2-29', '2024-02-29T08:30:00', '2024-02-29Z', '2024-02-29 ', '2023-02-29', '2024-04-31', '2024-00-01']) {
    assert.equal(dayShiftForDates(invalid, '2026-02-23'), null);
    assert.equal(dayShiftForDates('2026-02-23', invalid), null);
  }
});

test('uses local dive clock values for suggestions and device zone for UTC-only records', () => {
  assert.equal(matchingSessionWallTime({ basis: 'local_unverified', localWallTime: '2026-02-23T09:00:00' }, 'Pacific/Honolulu'), '2026-02-23T09:00:00');
  assert.equal(matchingSessionWallTime({ basis: 'utc', instantUTC: '2026-02-23T01:00:00Z' }, 'Asia/Hong_Kong'), '2026-02-23T09:00:00');
});

test('groups by matching windows or nearest same-day dive, leaving ties unresolved', () => {
  const windows = ['09:00:00', '14:00:00'].map((time, i) => { const wall = `2026-02-23T${time}`, startNs = wallTimeNanoseconds(wall); return { id: `${i}`, wall, startNs, endNs: startNs + 3600_000_000_000n }; });
  assert.equal(suggestRelativeAssignment('2026-02-23T09:30:00', windows).sessionId, '0');
  assert.equal(suggestRelativeAssignment('2026-02-23T13:00:00', windows).sessionId, '1');
  assert.equal(suggestRelativeAssignment('2026-02-23T12:00:00', windows).status, 'ambiguous');
  assert.equal(suggestRelativeAssignment('2026-02-24T09:00:00', windows).status, 'unassigned');
});

test('recognizes only plausible millisecond filenames as device-local estimates', () => {
  assert.ok(filenameTimeEstimate('1700000000000.jpg'));
  assert.equal(filenameTimeEstimate('camera-1700000000000.jpg'), null);
  assert.equal(filenameTimeEstimate('0000000000000.jpg'), null);
  assert.equal(filenameTimeEstimate('1700000000000.png'), null);
});

test('sequence grouping ignores absolute clock time and matches separated batches to dives in order', () => {
  const dives = ['09:00:00', '11:30:00'].map((time, i) => { const wall = `2026-02-23T${time}`, startNs = wallTimeNanoseconds(wall); return { id: `d${i}`, wall, startNs, endNs: startNs + 3600_000_000_000n }; });
  const photos = ['16:05:00', '16:10:00', '18:05:00', '18:15:00'].map((time, i) => ({ id: `p${i}`, wall: `2026-02-23T${time}` })).reverse();
  const { results, thresholds } = suggestSequenceAssignments(photos, dives);
  assert.equal(thresholds.get('2026-02-23'), 45);
  assert.deepEqual(['p0', 'p1', 'p2', 'p3'].map(id => results.get(id).sessionId), ['d0', 'd0', 'd1', 'd1']);
  assert.equal(results.get('p0').method, 'photo batches in order');
  assert.deepEqual(suggestSequenceAssignments(photos, dives, 120).results.get('p2').sessionId, 'd0');
});

test('sequence grouping does not invent splits and leaves equal boundary choices ambiguous', () => {
  const dives = ['09:00:00', '11:00:00'].map((time, i) => { const wall = `2026-02-23T${time}`, startNs = wallTimeNanoseconds(wall); return { id: `d${i}`, wall, startNs, endNs: startNs + 3600_000_000_000n }; });
  const photo = (id, time) => ({ id, wall: `2026-02-23T${time}` });
  const close = suggestSequenceAssignments([photo('a', '16:00:00'), photo('b', '16:05:00')], dives);
  assert.equal(close.results.get('a').sessionId, 'd0');
  assert.equal(close.results.get('b').sessionId, 'd0');
  const tied = suggestSequenceAssignments([photo('a', '16:00:00'), photo('b', '17:00:00'), photo('c', '18:00:00')], dives, 30);
  assert.equal(tied.results.get('a').status, 'ambiguous');
  assert.equal(tied.results.get('c').status, 'ambiguous');
  assert.equal(suggestSequenceAssignments([{ id: 'unknown', wall: null }, { id: 'next-day', wall: '2026-02-24T10:00:00' }], dives).results.size, 0);
  assert.throws(() => suggestSequenceAssignments([], dives, 0));
});

test('sequence grouping handles separate days and indistinguishable dive times', () => {
  const createDive = (id, wall) => { const startNs = wallTimeNanoseconds(wall); return { id, wall, startNs, endNs: startNs + 3600_000_000_000n }; };
  const dives = [createDive('first', '2026-02-23T09:00:00'), createDive('second', '2026-02-24T09:00:00')];
  const photos = [{ id: 'a', wall: '2026-02-23T16:00:00' }, { id: 'b', wall: '2026-02-24T16:00:00' }];
  const result = suggestSequenceAssignments(photos, dives);
  assert.equal(result.results.get('a').sessionId, 'first');
  assert.equal(result.results.get('b').sessionId, 'second');
  assert.equal(suggestSequenceAssignments([photos[0]], [dives[0], createDive('tied', dives[0].wall)]).results.get('a').status, 'ambiguous');
});

test('day alignment handles large selections and ignores invalid earlier times', () => {
  const photos = new Array(160_000).fill('1970-01-01T09:10:00');
  photos.push('1969-12-31T10:00:00', '1969-11-31T10:00:00', '1969-01-01T99:00:00', null);
  const dives = ['1970-01-03T09:00:00', '1970-01-02T09:00:00'];
  assert.equal(relativeDayShift(photos, dives), 2);
  assert.equal(relativeDayShift(photos, ['1969-12-30T01:00:00.123456789']), -1);
  assert.equal(relativeDayShift([null, '1969-11-31T10:00:00'], dives), null);
});

test('sequence grouping preserves day and candidate order across a large interleaved photo selection', () => {
  const days = Array.from({ length: 90 }, (_, index) => new Date(Date.UTC(2024, 0, index + 1)).toISOString().slice(0, 10));
  const windows = days.flatMap(day => [
    { id: `${day}-later`, wall: `${day}T13:00:00` },
    { id: `${day}-b`, wall: `${day}T09:00:00` },
    { id: `${day}-a`, wall: `${day}T09:00:00` },
  ]).map(window => {
    const startNs = wallTimeNanoseconds(window.wall);
    return { ...window, startNs, endNs: startNs + 3600_000_000_000n };
  });
  windows.push({ ...windows[1], id: 'invalid', endNs: windows[1].startNs - 1n });
  const reversedDays = days.slice().reverse();
  const photos = ['20:00:00', '18:00:00', '16:00:00'].flatMap(time =>
    Array.from({ length: 24 }, (_, index) => String(23 - index).padStart(3, '0')).flatMap(fraction =>
      reversedDays.map(day => ({ id: `${day}T${time}.${fraction}`, wall: `${day}T${time}.${fraction}` }))
    )
  );
  const { results, thresholds } = suggestSequenceAssignments(photos, windows);
  assert.equal(results.size, photos.length);
  assert.deepEqual([...thresholds.keys()], reversedDays);
  assert.equal([...results.keys()][0], `${days.at(-1)}T16:00:00.000`);
  for (const day of days) {
    const first = results.get(`${day}T16:00:00.000`);
    const second = results.get(`${day}T18:00:00.000`);
    assert.equal(thresholds.get(day), 60);
    assert.deepEqual(first.candidates, [`${day}-a`, `${day}-b`]);
    assert.deepEqual(second, first);
    assert.notEqual(second.candidates, first.candidates);
    assert.deepEqual(results.get(`${day}T20:00:00.023`), { status: 'suggested', sessionId: `${day}-later`, method: 'photo batches in order' });
  }
});

