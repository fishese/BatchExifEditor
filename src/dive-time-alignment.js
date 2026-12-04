import { correctCameraTime, wallTimeNanoseconds } from './time-and-assignment.js';
import { sessionWallTime } from './session-time.js';

function wholeSecondWall(wall) {
  if (typeof wall !== 'string') return null;
  try {
    const normalized = correctCameraTime(wall.length === 16 ? `${wall}:00` : wall, 0);
    return normalized.slice(0, 19);
  } catch {
    return null;
  }
}

/** Resolve a session's local start wall time using the active timezone (falling back to device timezone). */
export function diveStartWallTime(session, effectiveZone, deviceZone = '') {
  const start = session?.start;
  if (!start) return null;
  if (start.localWallTime) {
    return wholeSecondWall(start.localWallTime);
  }
  if (start.basis === 'utc') {
    const zone = (typeof effectiveZone === 'string' && effectiveZone.trim()) || (typeof deviceZone === 'string' && deviceZone.trim()) || '';
    if (!zone) return null;
    const resolved = sessionWallTime(start, { zone, zoneConfirmed: true });
    return resolved ? wholeSecondWall(resolved) : null;
  }
  return null;
}

/**
 * Compute cameraErrorSeconds so that `correctCameraTime(earliestPhotoWall, error)`
 * lands on `diveStartWall` (preserving any subseconds on each photo).
 */
export function diveRelativeOffsetSeconds(earliestPhotoWall, diveStartWall) {
  const photoWhole = wholeSecondWall(earliestPhotoWall);
  const diveWhole = wholeSecondWall(diveStartWall);
  if (!photoWhole || !diveWhole) return null;
  try {
    const photoNs = wallTimeNanoseconds(photoWhole);
    const diveNs = wallTimeNanoseconds(diveWhole);
    const diffSeconds = (photoNs - diveNs) / 1_000_000_000n;
    const result = Number(diffSeconds);
    return Number.isSafeInteger(result) ? result : null;
  } catch {
    return null;
  }
}

/**
 * For each assigned dive session with a valid start wall time, anchor the earliest
 * photo assigned to that dive to the dive's start time and return the integer-second
 * offset to apply to every photo in that dive.
 */
export function computeDiveStartAlignments(entries, sessionStartLookup) {
  const earliestBySession = new Map();
  for (const entry of entries) {
    if (!entry?.sessionId || !entry?.baseline) continue;
    let ns;
    try {
      ns = wallTimeNanoseconds(entry.baseline);
    } catch {
      continue;
    }
    const existing = earliestBySession.get(entry.sessionId);
    if (!existing || ns < existing.ns) {
      earliestBySession.set(entry.sessionId, { ns, baseline: entry.baseline });
    }
  }
  const alignments = new Map();
  for (const [sessionId, earliest] of earliestBySession) {
    const diveStartWall = sessionStartLookup.get(sessionId);
    if (!diveStartWall) continue;
    const offsetSeconds = diveRelativeOffsetSeconds(earliest.baseline, diveStartWall);
    if (offsetSeconds === null) continue;
    alignments.set(sessionId, { anchorBaseline: earliest.baseline, diveStartWall, offsetSeconds });
  }
  return alignments;
}

/**
 * Apply per-dive start alignment to a photo's baseline wall time, optionally
 * adding an extra manual adjustment in whole seconds.
 */
export function alignPhotoToDiveStart(baseline, alignment, extraErrorSeconds = 0) {
  if (!baseline || !alignment || !Number.isSafeInteger(alignment.offsetSeconds)) return null;
  if (!Number.isSafeInteger(extraErrorSeconds)) return null;
  const totalError = alignment.offsetSeconds + extraErrorSeconds;
  if (!Number.isSafeInteger(totalError)) return null;
  try {
    return correctCameraTime(baseline, totalError);
  } catch {
    return null;
  }
}
