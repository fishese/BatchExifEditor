import { alignWallTime } from './relative-matching.js';
import { sessionKey } from './session-identity.js';

const clockContext = session => JSON.stringify(session.start ?? null);

export function sessionClockSeconds(value) {
  if (typeof value !== 'string' || !/^[+-]?\d+$/.test(value.trim())) return null;
  const seconds = Number(value);
  return Number.isSafeInteger(seconds) ? seconds : null;
}

export function setSessionClockOverride(overrides, session, value) {
  const key = sessionKey(session);
  const next = { ...overrides };
  if (value === '') delete next[key];
  else next[key] = { context: clockContext(session), value };
  return next;
}

export function restoreSessionClockOverrides(saved, sessions) {
  if (saved === undefined) return {};
  const mapping = saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : null;
  return Object.fromEntries(sessions.flatMap(session => {
    const key = sessionKey(session);
    if (mapping && !Object.prototype.hasOwnProperty.call(mapping, key)) return [];
    const entry = mapping?.[key];
    const context = clockContext(session);
    if (typeof entry?.context === 'string' && entry.context !== context) return [];
    // Preserve a visibly invalid value so damaged saved options cannot silently use the batch clock.
    const value = entry?.context === context && typeof entry.value === 'string' && entry.value !== '' ? entry.value : 'Invalid saved value';
    return [[key, { context, value }]];
  }));
}

export function assignedCaptureTime(baseline, dayShift, batchSeconds, sessionId, overrides) {
  if (!sessionId || !Number.isSafeInteger(batchSeconds)) return { corrected: null, override: null };
  const entry = overrides[sessionId];
  const override = entry ? sessionClockSeconds(entry.value) : null;
  return { corrected: alignWallTime(baseline, dayShift, entry ? override : batchSeconds), override };
}

export function lockChangedSessionClockSources(batch, photos, overrides, locked) {
  if (Object.keys(overrides).length === 0) return;
  const previous = new Map((batch.sources || []).map(source => [source.uri, source]));
  for (const photo of photos) {
    const source = previous.get(photo.uri);
    if (photo.metadataStatus === 'unreadable' || !source || !Number.isSafeInteger(source.size) || source.size < 0 ||
      !Number.isSafeInteger(source.modified) || source.modified < 0 ||
      source.size !== photo.size || source.modified !== photo.modified) locked.add(photo.uri);
  }
}
