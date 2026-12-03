// Wall times are deliberately represented without a timezone. Camera error is
// camera display minus corrected local time, in seconds.
export function correctCameraTime(original, offsetSeconds) {
  if (typeof original !== 'string' || !Number.isSafeInteger(offsetSeconds)) throw new TypeError('Invalid time or offset');
  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(\.\d{1,9})?$/.exec(original);
  if (!match) throw new Error('Expected a local wall time without timezone');
  const [, y, m, d, h, min, s, fraction = ''] = match;
  const date = new Date(0);
  date.setUTCFullYear(Number(y), Number(m) - 1, Number(d));
  date.setUTCHours(Number(h), Number(min), Number(s), 0);
  if (date.getUTCFullYear() !== Number(y) || date.getUTCMonth() !== Number(m) - 1 || date.getUTCDate() !== Number(d) || date.getUTCHours() !== Number(h) || date.getUTCMinutes() !== Number(min) || date.getUTCSeconds() !== Number(s)) throw new Error('Invalid wall time');
  date.setTime(date.getTime() - offsetSeconds * 1000);
  if (!Number.isFinite(date.getTime()) || date.getUTCFullYear() < 0 || date.getUTCFullYear() > 9999) throw new Error('Corrected wall time out of range');
  return date.toISOString().slice(0, 19) + fraction;
}

// An anchor is an estimate from two local wall-clock readings, not a timezone
// conversion. Whole seconds are used because the batch correction uses seconds.
export function estimateCameraError(cameraWall, actualWall) {
  const camera = correctCameraTime(cameraWall, 0).split('.')[0];
  const actual = correctCameraTime(actualWall, 0).split('.')[0];
  const seconds = (Date.parse(`${camera}Z`) - Date.parse(`${actual}Z`)) / 1000;
  if (!Number.isSafeInteger(seconds)) throw new Error('Could not estimate camera error');
  return seconds;
}

export function validatedAnchorClock(evidence) {
  const { photoUri, baseline, dayShift } = evidence ?? {};
  if (typeof photoUri !== 'string' || !/^content:\/\/.+/.test(photoUri) || dayShift !== null && !Number.isSafeInteger(dayShift)) return null;
  try {
    return correctCameraTime(baseline, 0) === baseline ? { photoUri, baseline, dayShift } : null;
  } catch {
    return null;
  }
}

// Inputs must already be resolved to comparable local wall times. Unknown or
// unconfirmed time bases are excluded by the caller and must never be guessed.
export function suggestAssignment(photoTimeMs, sessions, paddingMs = 900000) {
  if (!Number.isFinite(photoTimeMs) || !Number.isFinite(paddingMs) || paddingMs < 0) throw new TypeError('Invalid time or padding');
  const valid = sessions.filter(s => Number.isFinite(s.start) && Number.isFinite(s.end) && s.start <= s.end);
  const exact = valid.filter(s => photoTimeMs >= s.start && photoTimeMs <= s.end);
  const candidates = exact.length ? exact : valid.filter(s => photoTimeMs >= s.start - paddingMs && photoTimeMs <= s.end + paddingMs);
  if (candidates.length === 1) return { status: 'suggested', sessionId: candidates[0].id };
  if (candidates.length > 1) return { status: 'ambiguous', candidates: candidates.map(s => s.id) };
  return { status: 'unassigned' };
}

export function assignmentForPhoto(photo, sessions, paddingMs) {
  if (photo.manualAssignment !== undefined) return { status: 'manual', sessionId: photo.manualAssignment };
  if (!Number.isFinite(photo.correctedTimeMs)) return { status: 'unassigned' };
  return suggestAssignment(photo.correctedTimeMs, sessions, paddingMs);
}

export function exifWallTime(value, subseconds = null) {
  if (typeof value !== 'string') return null;
  const match = /^(\d{4}):(\d{2}):(\d{2}) (\d{2}:\d{2}:\d{2})$/.exec(value);
  if (!match) return null;
  if (subseconds !== null && subseconds !== undefined && !/^\d{1,9}$/.test(subseconds)) return null;
  const wall = `${match[1]}-${match[2]}-${match[3]}T${match[4]}${subseconds ? `.${subseconds}` : ''}`;
  try { return correctCameraTime(wall, 0); } catch { return null; }
}

// Nanosecond arithmetic avoids silently rounding an assignment across a time
// window boundary. These values represent wall times, not geographic instants.
export function wallTimeNanoseconds(wall) {
  const valid = correctCameraTime(wall, 0);
  const [whole, fraction = ''] = valid.split('.');
  const millis = Date.parse(`${whole}Z`);
  if (!Number.isSafeInteger(millis)) throw new Error('Unsupported wall time');
  return BigInt(millis) * 1_000_000n + BigInt((fraction + '000000000').slice(0, 9));
}

export function suggestWallAssignment(wall, sessions, paddingSeconds = 900) {
  if (!Number.isSafeInteger(paddingSeconds) || paddingSeconds < 0) throw new TypeError('Invalid padding');
  const time = wallTimeNanoseconds(wall), pad = BigInt(paddingSeconds) * 1_000_000_000n;
  const valid = sessions.filter(s => typeof s.startNs === 'bigint' && typeof s.endNs === 'bigint' && s.startNs <= s.endNs);
  const exact = valid.filter(s => time >= s.startNs && time <= s.endNs);
  const candidates = exact.length ? exact : valid.filter(s => time >= s.startNs - pad && time <= s.endNs + pad);
  if (candidates.length === 1) return { status: 'suggested', sessionId: candidates[0].id };
  if (candidates.length > 1) return { status: 'ambiguous', candidates: candidates.map(s => s.id) };
  return { status: 'unassigned' };
}
