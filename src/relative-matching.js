import { correctCameraTime, suggestWallAssignment, wallTimeNanoseconds } from './time-and-assignment.js';
import { sessionWallTime } from './session-time.js';

// These are suggestions for the read-only preview, not verified capture times.
export function filenameTimeEstimate(name) {
  const match = /^(\d{13})\.(?:jpe?g)$/i.exec(name || '');
  if (!match) return null;
  const ms = Number(match[1]);
  if (ms < Date.UTC(2000, 0, 1) || ms >= Date.UTC(2100, 0, 1)) return null;
  const date = new Date(ms), pad = value => String(value).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}.${String(date.getMilliseconds()).padStart(3, '0')}`;
}

export function matchingSessionWallTime(start, deviceZone) {
  if (!start) return null;
  if (start.localWallTime) {
    try { return correctCameraTime(start.localWallTime.length === 16 ? `${start.localWallTime}:00` : start.localWallTime, 0); } catch { return null; }
  }
  if (start.basis === 'utc') return sessionWallTime(start, { zone: deviceZone, zoneConfirmed: true });
  return null;
}

function earliestDay(walls) {
  let earliest = null;
  for (const wall of walls) {
    try {
      const day = correctCameraTime(wall, 0).slice(0, 10);
      if (earliest === null || day < earliest) earliest = day;
    } catch { /* Unknown or invalid times cannot establish the first day. */ }
  }
  return earliest;
}

export function dayShiftForDates(photoDate, diveDate) {
  if (typeof photoDate !== 'string' || typeof diveDate !== 'string') return null;
  try {
    const photoMidnight = wallTimeNanoseconds(`${photoDate}T00:00:00`);
    const diveMidnight = wallTimeNanoseconds(`${diveDate}T00:00:00`);
    return Number((diveMidnight - photoMidnight) / 86_400_000_000_000n);
  } catch {
    return null;
  }
}

export function relativeDayShift(photoWalls, sessionWalls) {
  return dayShiftForDates(earliestDay(photoWalls), earliestDay(sessionWalls));
}

export function alignWallTime(wall, dayShift, clockErrorSeconds) {
  if (!wall || !Number.isSafeInteger(dayShift) || !Number.isSafeInteger(clockErrorSeconds)) return null;
  try { return correctCameraTime(wall, clockErrorSeconds - dayShift * 86400); } catch { return null; }
}

export function suggestRelativeAssignment(wall, windows) {
  const normal = suggestWallAssignment(wall, windows);
  if (normal.status !== 'unassigned') return { ...normal, method: 'time window' };
  const target = wallTimeNanoseconds(wall), day = wall.slice(0, 10);
  const sameDay = windows.filter(item => item.wall?.slice(0, 10) === day);
  if (!sameDay.length) return normal;
  const distance = item => target < item.startNs ? item.startNs - target : target > item.endNs ? target - item.endNs : 0n;
  let best = null, matches = [];
  for (const item of sameDay) {
    const delta = distance(item);
    if (best === null || delta < best) { best = delta; matches = [item.id]; }
    else if (delta === best) matches.push(item.id);
  }
  return matches.length === 1 ? { status: 'suggested', sessionId: matches[0], method: 'nearest time on aligned day' } : { status: 'ambiguous', candidates: matches, method: 'nearest time on aligned day' };
}

// Group each aligned calendar day independently. Split only at substantial
// photo gaps; never manufacture enough batches just to fill every dive.
export function suggestSequenceAssignments(photos, windows, gapMinutes = null) {
  if (gapMinutes !== null && (!Number.isFinite(gapMinutes) || gapMinutes < 1 || gapMinutes > 1440)) throw new RangeError('Gap must be between 1 and 1440 minutes');
  const results = new Map(), thresholds = new Map(), days = new Map();
  for (const photo of photos) {
    try {
      const time = wallTimeNanoseconds(photo.wall), day = photo.wall.slice(0, 10);
      if (!days.has(day)) days.set(day, []);
      days.get(day).push({ id: photo.id, time });
    } catch { /* Unknown photo times stay unassigned. */ }
  }
  if (!days.size) return { results, thresholds };
  const windowsByDay = new Map();
  for (const item of windows) {
    const day = item.wall?.slice(0, 10);
    if (!days.has(day) || typeof item.startNs !== 'bigint' || typeof item.endNs !== 'bigint' || item.startNs > item.endNs) continue;
    if (!windowsByDay.has(day)) windowsByDay.set(day, []);
    windowsByDay.get(day).push(item);
  }
  for (const [day, items] of days) {
    const dives = windowsByDay.get(day);
    if (!dives) continue;
    dives.sort((a, b) => a.startNs < b.startNs ? -1 : a.startNs > b.startNs ? 1 : String(a.id).localeCompare(String(b.id)));
    items.sort((a, b) => a.time < b.time ? -1 : a.time > b.time ? 1 : String(a.id).localeCompare(String(b.id)));
    const surfaceGaps = dives.slice(1).map((dive, i) => Number(dive.startNs - dives[i].endNs) / 60_000_000_000).filter(value => value > 0 && Number.isFinite(value)).sort((a, b) => a - b);
    const median = surfaceGaps.length ? surfaceGaps[Math.floor(surfaceGaps.length / 2)] : 60;
    const threshold = gapMinutes ?? Math.max(10, Math.min(60, Math.round(median / 2)));
    thresholds.set(day, threshold);
    const thresholdNs = BigInt(Math.round(threshold * 60_000_000_000));
    const gaps = items.slice(1).map((item, index) => ({ index: index + 1, duration: item.time - items[index].time }))
      .filter(gap => gap.duration >= thresholdNs)
      .sort((a, b) => a.duration > b.duration ? -1 : a.duration < b.duration ? 1 : a.index - b.index);
    const maxSplits = dives.length - 1;
    // Equal cutoff gaps cannot tell us which split belongs to which dive.
    if (maxSplits > 0 && gaps.length > maxSplits && gaps[maxSplits - 1].duration === gaps[maxSplits].duration) {
      const candidates = dives.map(dive => dive.id);
      for (const item of items) results.set(item.id, { status: 'ambiguous', candidates: candidates.slice(), method: 'photo batches in order' });
      continue;
    }
    const diveIdsByStart = new Map();
    for (const dive of dives) {
      if (!diveIdsByStart.has(dive.startNs)) diveIdsByStart.set(dive.startNs, []);
      diveIdsByStart.get(dive.startNs).push(dive.id);
    }
    const splits = new Set(gaps.slice(0, maxSplits).map(gap => gap.index));
    let batch = 0;
    for (let i = 0; i < items.length; i++) {
      if (splits.has(i)) batch++;
      const candidates = diveIdsByStart.get(dives[batch].startNs);
      results.set(items[i].id, candidates.length === 1
        ? { status: 'suggested', sessionId: candidates[0], method: 'photo batches in order' }
        : { status: 'ambiguous', candidates: candidates.slice(), method: 'photo batches in order' });
    }
  }
  return { results, thresholds };
}
