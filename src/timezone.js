import { correctCameraTime } from './time-and-assignment.js';

export function getDeviceTimeZone(readZone = () => Intl.DateTimeFormat().resolvedOptions().timeZone) {
  try {
    const zone = readZone();
    // Intl also accepts numeric offsets, which cannot supply historical zone rules.
    if (typeof zone !== 'string' || !/^[A-Za-z]/.test(zone)) return '';
    new Intl.DateTimeFormat('en', { timeZone: zone });
    return zone;
  } catch { return ''; }
}

export function initialSiteZone(deviceZone, readSavedZone = () => localStorage.getItem('pme.preferredZone')) {
  try {
    const saved = readSavedZone();
    return typeof saved === 'string' && saved.trim() ? saved.trim() : (deviceZone || '');
  }
  catch { return deviceZone || ''; }
}

export function resolveWallTimeForPreview(wallTime, zone) {
  if (!wallTime || !zone) return null;
  try {
    const resolved = resolveWallTime(wallTime, zone);
    return {
      status: resolved.status,
      candidates: resolved.candidates.map(c => ({ epochMillis: c.instantMs, offsetMinutes: c.offsetMinutes })),
      zone,
      wallTime,
    };
  } catch {
    return { status: 'invalid', candidates: [], zone, wallTime };
  }
}

// Return all possible instants, rather than silently selecting either side of
// a DST overlap. Zone confirmation is a separate caller responsibility.
export function resolveWallTime(wallTime, zone) {
  const valid = correctCameraTime(wallTime, 0);
  if (!/^\d{4}-/.test(valid) || Number(valid.slice(0, 4)) < 1000) throw new Error('Unsupported year');
  const localMs = Date.parse(`${valid}Z`);
  const formatter = new Intl.DateTimeFormat('en-CA', {
    timeZone: zone, calendar: 'gregory', numberingSystem: 'latn', hourCycle: 'h23',
    year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit',
  });
  function fields(ms) {
    return Object.fromEntries(formatter.formatToParts(ms).filter(p => p.type !== 'literal').map(p => [p.type, p.value]));
  }
  const desired = valid.slice(0, 19);
  const offsets = new Set();
  for (let hours = -48; hours <= 48; hours += 3) {
    const instant = Math.floor((localMs + hours * 3600000) / 1000) * 1000;
    const p = fields(instant);
    const rendered = Date.UTC(+p.year, +p.month - 1, +p.day, +p.hour, +p.minute, +p.second);
    const offset = (rendered - instant) / 60000;
    if (!Number.isInteger(offset)) throw new Error('Historical sub-minute timezone offset unsupported');
    offsets.add(offset);
  }
  const candidates = [];
  for (const offsetMinutes of offsets) {
    const instantMs = localMs - offsetMinutes * 60000;
    const p = fields(instantMs);
    const rendered = `${p.year}-${p.month}-${p.day}T${p.hour}:${p.minute}:${p.second}`;
    if (rendered === desired) candidates.push({ instantMs, offsetMinutes });
  }
  candidates.sort ( (a, b) => a.instantMs - b.instantMs );
  return { status: candidates.length === 0 ? 'gap' : candidates.length === 1 ? 'unique' : 'ambiguous', candidates };
}
