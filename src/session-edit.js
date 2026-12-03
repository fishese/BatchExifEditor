// Retain the imported fields on first local edit for provenance and comparison.
export function editSession(session, edit) {
  const sourceSnapshot = session.sourceSnapshot || structuredClone({ site: session.site, start: session.start, durationSeconds: session.durationSeconds, gps: session.gps, description: session.description });
  const start = edit.startChanged
    ? { basis: edit.localWallTime ? 'local_unverified' : 'unknown', localWallTime: edit.localWallTime || null, instantUTC: null, explicitOffsetMinutes: null, confirmationState: 'unconfirmed' }
    : structuredClone(session.start);
  return { ...session, sourceSnapshot, site: edit.site, start, durationSeconds: edit.durationSeconds, gps: edit.gps ? { ...edit.gps } : null, gpsWarning: edit.gps ? null : session.gpsWarning ?? null, description: edit.description, locallyEdited: true };
}
