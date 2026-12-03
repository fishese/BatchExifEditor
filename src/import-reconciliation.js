import { appendUniqueSessions } from './diveframe.js';

const fields = ['site', 'start', 'durationSeconds', 'gps', 'description', 'buddies'];
const key = session => JSON.stringify([session.origin.sourceType, session.origin.recordId]);

export function prepareSessionImport(existing, incoming, mode) {
  if (!Array.isArray(existing) || !Array.isArray(incoming) || incoming.length === 0) throw new Error('The import contains no sessions.');
  if (mode === 'replace') return { sessions: [...incoming], duplicates: [], resetAssignments: true };
  if (mode === 'append') return { ...appendUniqueSessions(existing, incoming), resetAssignments: false };
  throw new Error('Choose how to import the sessions.');
}

export function duplicateDiffs(existing, duplicates) {
  const byKey = new Map(existing.map(session => [key(session), session]));
  return duplicates.flatMap(incoming => {
    const current = byKey.get(key(incoming));
    if (!current) return [];
    const changes = fields.filter(field => JSON.stringify(current[field] ?? null) !== JSON.stringify(incoming[field] ?? null)).map(field => ({ field, current: structuredClone(current[field] ?? null), incoming: structuredClone(incoming[field] ?? null) }));
    return [{ currentKey: key(current), incoming: structuredClone(incoming), locallyEdited: current.locallyEdited === true, changes }];
  });
}

export function replaceDuplicate(existing, diff) {
  return existing.map(current => key(current) !== diff.currentKey ? current : { ...structuredClone(diff.incoming), origin: { ...current.origin, lastImportSource: diff.incoming.origin.sourceId } });
}
