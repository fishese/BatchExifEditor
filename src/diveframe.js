// Import data into a source-neutral model; never interpret a local time as UTC.
export function importDiveFrame(text, sourceId) {
  if (typeof text !== 'string' || text.length > 5_000_000 || !sourceId) throw new Error('Invalid import');
  let data;
  try { data = JSON.parse(text); } catch { throw new Error('Invalid JSON'); }
  if (!data || data.format !== 'diveframe.photo-metadata' || data.version !== 1 || !Array.isArray(data.dives)) throw new Error('Unsupported DiveFrame format');
  const ids = new Set();
  return data.dives.map((d) => {
    if (!d || typeof d.id !== 'string' || !d.id || ids.has(d.id)) throw new Error('Missing or duplicate dive ID');
    ids.add(d.id);
    const basis = d.start?.basis ?? 'unknown';
    if (!['utc', 'offset_aware', 'local_unverified', 'unknown'].includes(basis)) throw new Error('Unsupported time basis');
    const duration = d.duration_seconds;
    if (duration != null && (!Number.isFinite(duration) || duration < 0)) throw new Error('Invalid duration');
    const gps = d.site?.gps;
    const validGps = gps && Number.isFinite(gps.latitude) && Number.isFinite(gps.longitude) && Math.abs(gps.latitude) <= 90 && Math.abs(gps.longitude) <= 180;
    return {
      origin: { sourceType: 'diveframe-v1', sourceId, recordId: d.id },
      // Preserve exporter extensions (including merged-member metadata) locally
      // without guessing their semantics before the implemented schema is known.
      sourceRecord: structuredClone(d),
      start: { basis, localWallTime: typeof d.start?.local === 'string' ? d.start.local : null, instantUTC: typeof d.start?.utc === 'string' ? d.start.utc : null, explicitOffsetMinutes: Number.isInteger(d.start?.utc_offset_minutes) ? d.start.utc_offset_minutes : null, confirmationState: 'unconfirmed' },
      durationSeconds: duration ?? null,
      number: d.number ?? null,
      site: typeof d.site?.name === 'string' ? d.site.name : '',
      gps: validGps ? { latitude: gps.latitude, longitude: gps.longitude, source: gps.source ?? null } : null,
      description: typeof d.description === 'string' ? d.description : '',
      buddies: Array.isArray(d.buddies) ? structuredClone(d.buddies) : null,
      gpsWarning: gps && !validGps ? 'Invalid coordinates; GPS unavailable' : null,
    };
  });
}

// A repeated DiveFrame ID is never silently merged or replaced. The caller can
// present the duplicate records for explicit reconciliation in a later step.
export function appendUniqueSessions(existing, incoming) {
  const seen = new Set(existing.map(s => `${s.origin.sourceType}\u0000${s.origin.recordId}`));
  const added = [], duplicates = [];
  for (const session of incoming) {
    const key = `${session.origin.sourceType}\u0000${session.origin.recordId}`;
    if (seen.has(key)) duplicates.push(session);
    else { seen.add(key); added.push(session); }
  }
  return { sessions: [...existing, ...added], duplicates };
}
