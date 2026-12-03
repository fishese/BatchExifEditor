// Size and mtime can reveal changes, but do not establish content identity.
export function restoreMoves(batch, photos, validSessions) {
  const sources = new Map((batch.sources || []).map(source => [source.uri, source]));
  const moves = batch.moves || {}, restored = {}, present = new Set(photos.map(photo => photo.uri));
  let dropped = Object.keys(moves).filter(uri => !present.has(uri)).length;
  for (const photo of photos) {
    if (!Object.prototype.hasOwnProperty.call(moves, photo.uri)) continue;
    const old = sources.get(photo.uri), selected = moves[photo.uri];
    const matching = photo.metadataStatus !== 'unreadable' && old && old.size >= 0 && old.modified >= 0 && old.size === photo.size && old.modified === photo.modified;
    if (matching && (selected === '' || validSessions.has(selected))) restored[photo.uri] = selected;
    else { restored[photo.uri] = ''; dropped++; }
  }
  return { moves: restored, dropped };
}

// Sources flagged during a review stay unassigned after the requested rescan,
// even when their size and timestamp happen to match the saved hints.
export function lockRescannedSources(restored, photos, required) {
  const moves = { ...restored.moves }; let dropped = restored.dropped;
  for (const photo of photos) {
    if (!required.has(photo.uri)) continue;
    if (moves[photo.uri] !== '') dropped++;
    moves[photo.uri] = '';
  }
  return { moves, dropped };
}
