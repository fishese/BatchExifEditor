// A per-session suggestion takes precedence over the batch zone, even when it
// has not been confirmed. Confirmation is tied to the session's start context.
export function sessionZoneContext(session) {
  return JSON.stringify([session?.start ?? null, session?.site ?? '', session?.gps ?? null]);
}

export function effectiveSessionZone(session, suggestion, confirmation, batch) {
  const zone = typeof suggestion === 'string' ? suggestion.trim() : '';
  if (zone) return { zone, confirmed: confirmation?.zone === zone && confirmation?.context === sessionZoneContext(session) && (batch?.revision === undefined || confirmation?.revision === batch.revision), source: 'session' };
  return { zone: typeof batch?.zone === 'string' ? batch.zone.trim() : '', confirmed: Boolean(batch?.confirmed && batch?.zone?.trim()), source: 'batch' };
}
