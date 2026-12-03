import { correctCameraTime, wallTimeNanoseconds } from './time-and-assignment.js';

function normalize(value) {
  if (typeof value !== 'string') return null;
  const wall = /^\d{4}-\d\d-\d\dT\d\d:\d\d$/.test(value) ? `${value}:00` : value;
  try { return correctCameraTime(wall, 0); } catch { return null; }
}
function instant(value) {
  if (typeof value !== 'string') return null;
  const match = /^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?)(Z|[+-]\d\d:\d\d)$/.exec(value);
  if (!match || !normalize(match[1])) return null;
  let offsetMinutes = 0;
  if (match[2] !== 'Z') {
    const hours = Number(match[2].slice(1, 3)), minutes = Number(match[2].slice(4, 6));
    if (hours > 14 || minutes > 59 || (hours === 14 && minutes !== 0)) return null;
    offsetMinutes = (match[2][0] === '-' ? -1 : 1) * (hours * 60 + minutes);
  }
  const time = Date.parse(value);
  if (!Number.isFinite(time)) return null;
  try { return { millis: time, nanoseconds: wallTimeNanoseconds(match[1]) - BigInt(offsetMinutes) * 60_000_000_000n }; }
  catch { return null; }
}

// Returns a wall-clock comparison value only with the required confirmation.
export function sessionWallTime(start, options = {}) {
  if (!start) return null;
  if (start.basis === 'local_unverified') return options.localConfirmed ? normalize(start.localWallTime) : null;
  if (start.basis === 'offset_aware') {
    const local = normalize(start.localWallTime), offset = start.explicitOffsetMinutes;
    if (!local || !Number.isInteger(offset) || Math.abs(offset) > 14 * 60) return null;
    if (start.instantUTC) {
      const utc = instant(start.instantUTC);
      if (utc === null || wallTimeNanoseconds(local) - BigInt(offset) * 60_000_000_000n !== utc.nanoseconds) return null;
    }
    return local;
  }
  if (start.basis === 'utc') {
    if (!options.zoneConfirmed || !options.zone) return null;
    const time = instant(start.instantUTC);
    if (time === null) return null;
    try {
      const formatter = new Intl.DateTimeFormat('en-CA', { timeZone: options.zone, calendar: 'gregory', numberingSystem: 'latn', hourCycle: 'h23', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit' });
      const parts = Object.fromEntries(formatter.formatToParts(time.millis).filter(p => p.type !== 'literal').map(p => [p.type, p.value]));
      const fraction = /\.(\d{1,9})(?:Z|[+-]\d\d:\d\d)$/.exec(start.instantUTC)?.[1];
      return normalize(`${parts.year}-${parts.month}-${parts.day}T${parts.hour}:${parts.minute}:${parts.second}${fraction ? `.${fraction}` : ''}`);
    } catch { return null; }
  }
  return null;
}
