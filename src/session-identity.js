export const sessionKey = session => JSON.stringify([session.origin.sourceType, session.origin.sourceId || '', session.origin.recordId]);

export function removeSessionAssignments(moves, removedKey) {
  return Object.fromEntries(Object.entries(moves).map(([uri, key]) => [uri, key === removedKey ? '' : key]));
}
