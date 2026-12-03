export const SOURCE_MUTATION_KEY = 'pme.sourceMutation.v1';
const batchKey = 'pme.batch.v1';
const sourceUris = sources => [...new Set((sources || []).map(source => source?.uri).filter(uri => typeof uri === 'string' && uri.startsWith('content://')))];

// Local preview invalidation only. This marker is never an executable job or an
// exported report, and it must never be used to replay an interrupted mutation.
export function readSourceMutation(storage) {
  const raw = storage.getItem(SOURCE_MUTATION_KEY);
  if (raw === null) return null;
  try {
    const value = JSON.parse(raw);
    if (value?.version === 1 && typeof value.id === 'string' && ['batch', 'restore'].includes(value.kind)
        && Array.isArray(value.uris) && value.uris.every(uri => typeof uri === 'string' && uri.startsWith('content://'))
        && typeof value.fallback === 'boolean' && (value.settled === undefined || typeof value.settled === 'boolean')) return { ...value, raw };
  } catch { /* A damaged marker cannot establish that the preview is current. */ }
  return { invalid: true, uris: [], fallback: true, raw };
}

export function sourceMutationUris(marker, sources = []) {
  return [...new Set([...(marker?.uris || []), ...(marker?.fallback ? sourceUris(sources) : [])])];
}

export function createSourceMutation(kind, reviewed, drafts, currentSources, id, rememberedSources = []) {
  const grouped = new Map();
  for (const draft of drafts || []) {
    const entries = grouped.get(draft.reviewId) || [];
    entries.push(draft); grouped.set(draft.reviewId, entries);
  }
  let fallback = !Array.isArray(reviewed) || reviewed.length === 0;
  const uris = [];
  for (const item of reviewed || []) {
    const entries = grouped.get(item.reviewId) || [];
    const matches = sourceUris(entries);
    if (entries.length !== 1 || matches.length !== 1 || matches.some(uri => uris.includes(uri))
        || (item.uri !== undefined && item.uri !== matches[0])) fallback = true;
    uris.push(...matches, ...sourceUris([item]));
  }
  // A provider can expose the same photo under a different URI. If a
  // candidate is absent from a selection, no exact match can rule out an alias.
  const live = new Set(sourceUris(currentSources)), saved = new Set(sourceUris(rememberedSources));
  if (uris.some(uri => (live.size && !live.has(uri)) || (saved.size && !saved.has(uri)))) fallback = true;
  return { version: 1, id, kind, fallback, uris: [...new Set([...uris, ...(fallback ? [...live, ...saved] : [])])] };
}

function persistRescanLocks(storage, marker, currentSources = []) {
  const raw = storage.getItem(batchKey);
  if (raw === null) return;
  const saved = JSON.parse(raw);
  if (!saved || typeof saved !== 'object' || Array.isArray(saved)) throw new Error('Saved photo selection needs review');
  const sources = Array.isArray(saved.sources) ? saved.sources : (saved.photoUris || []).map(uri => ({ uri }));
  const present = new Set(sourceUris(sources));
  const affected = sourceMutationUris(marker, [...sources, ...currentSources]).filter(uri => present.has(uri));
  const needsRescan = [...new Set([...(Array.isArray(saved.needsRescan) ? saved.needsRescan : []), ...affected])];
  const encoded = JSON.stringify({ ...saved, needsRescan });
  storage.setItem(batchKey, encoded);
  if (storage.getItem(batchKey) !== encoded) throw new Error('Source recheck readback differs');
}

function settleSourceMutation(storage, marker, currentSources) {
  try {
    // Keep the marker until the selection's rescan locks have been saved. A
    // storage failure leaves conservative evidence for the next app entry.
    persistRescanLocks(storage, marker, currentSources);
    const expected = marker.raw ?? JSON.stringify(marker);
    if (storage.getItem(SOURCE_MUTATION_KEY) === expected) {
      const saved = JSON.parse(storage.getItem(batchKey) || 'null');
      const settled = { version: 1, id: marker.id || 'recovered-marker', kind: marker.kind || 'batch',
        fallback: marker.fallback, settled: true, uris: sourceMutationUris(marker, [...(saved?.sources || []), ...(currentSources || [])]) };
      storage.setItem(SOURCE_MUTATION_KEY, JSON.stringify(settled));
    }
  } catch { /* Retain pending evidence and allow results/recovery to remain usable. */ }
}

export function checkSourceMutationCanStart(storage) {
  let prior;
  try { prior = readSourceMutation(storage); }
  catch {
    const error = new Error('Could not read the saved source recheck. The edit or restore was not started.');
    error.sourceMutationNotStarted = true;
    throw error;
  }
  if (prior && !prior.settled) {
    const error = new Error('Check saved batches and rescan affected photos before another edit or restore.');
    error.sourceMutationNotStarted = true;
    throw error;
  }
  return prior;
}

export async function withSourceMutation(storage, marker, invalidate, mutate, currentSources = []) {
  const prior = checkSourceMutationCanStart(storage);
  if (prior) marker = { ...marker, fallback: marker.fallback || prior.fallback,
    uris: [...new Set([...marker.uris, ...sourceMutationUris(prior, currentSources)])] };
  try {
    const encoded = JSON.stringify(marker);
    storage.setItem(SOURCE_MUTATION_KEY, encoded);
    if (storage.getItem(SOURCE_MUTATION_KEY) !== encoded) throw new Error('Pending source recheck readback differs');
    persistRescanLocks(storage, marker, currentSources);
  } catch {
    const error = new Error('Could not save the required source recheck. The edit or restore was not started.');
    error.sourceMutationNotStarted = true; throw error;
  }
  invalidate(marker);
  try { return await mutate(); }
  finally {
    // Reapply after completion: a scan performed while Android was still
    // editing cannot be relied on as the final post-write observation.
    invalidate(marker);
  }
}

export function observeSourceMutation(storage, requested, status, ownOperationActive, invalidate, currentSources = []) {
  const marker = readSourceMutation(storage);
  // The snapshot must have fenced this exact marker. An older idle response
  // and the foreground batch flag alone say nothing about an outstanding restore.
  if (marker && !marker.settled && marker.raw === requested?.raw && !ownOperationActive
      && status?.sourceMutationIdle === true && status.running === false) {
    invalidate(marker);
    settleSourceMutation(storage, marker, currentSources);
  }
  return readSourceMutation(storage);
}

// Every normal selection-persistence effect must preserve marker locks. A
// stale render may otherwise overwrite a synchronously persisted needsRescan.
export function persistSelectionWithMutationLocks(storage, value) {
  const present = new Set(sourceUris(value.sources));
  const markerLocks = sourceMutationUris(readSourceMutation(storage), value.sources).filter(uri => present.has(uri));
  const merged = { ...value, needsRescan: [...new Set([...(value.needsRescan || []), ...markerLocks])] };
  storage.setItem(batchKey, JSON.stringify(merged));
  return merged;
}

export function acknowledgeSourceRescan(storage, markerAtStart, photos) {
  const marker = readSourceMutation(storage), fresh = new Set(sourceUris(photos));
  // A scan that started while mutation was possible cannot certify final bytes.
  if (fresh.size && marker?.settled && markerAtStart?.settled && marker.raw === markerAtStart.raw) {
    const uris = marker.uris.filter(uri => !fresh.has(uri));
    if (uris.length === 0) storage.removeItem(SOURCE_MUTATION_KEY);
    else {
      const { raw, ...remaining } = marker;
      storage.setItem(SOURCE_MUTATION_KEY, JSON.stringify({ ...remaining, fallback: false, uris }));
    }
  }
  return sourceMutationUris(readSourceMutation(storage), photos).filter(uri => fresh.has(uri));
}
