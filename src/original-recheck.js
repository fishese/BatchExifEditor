const validHash = value => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);

// Native results must contain exactly one recognized result for each requested
// source. A malformed success is not evidence that the source was checked.
export function normalizeOriginalAccess(sources, results) {
  const grouped = new Map();
  for (const result of Array.isArray(results) ? results : []) {
    if (!result || typeof result.uri !== 'string') continue;
    const values = grouped.get(result.uri) || [];
    values.push(result); grouped.set(result.uri, values);
  }
  const recognized = new Set(['source changed', 'source unknown', 'permission required', 'unsupported', 'unavailable']);
  return Object.fromEntries((sources || []).map(({ uri }) => {
    const values = grouped.get(uri) || [];
    const result = values.length === 1 ? values[0] : null;
    if (result?.state === 'original bytes fingerprinted' && validHash(result.sha256)) return [uri, { state: result.state, sha256: result.sha256 }];
    if (recognized.has(result?.state)) return [uri, { state: result.state, sha256: null }];
    return [uri, { state: 'source unknown', sha256: null }];
  }));
}

// Compare only previously completed SHA-256 checks from this review. Missing,
// duplicated or malformed native results are inconclusive, never a match.
export function compareOriginalFingerprints(previous, results) {
  const grouped = new Map();
  for (const result of Array.isArray(results) ? results : []) {
    if (!result || typeof result.uri !== 'string') continue;
    const values = grouped.get(result.uri) || [];
    values.push(result); grouped.set(result.uri, values);
  }
  const comparisons = {};
  for (const [uri, baseline] of Object.entries(previous || {})) {
    if (baseline?.state !== 'original bytes fingerprinted' || !validHash(baseline.sha256)) continue;
    const values = grouped.get(uri) || [];
    if (values.length !== 1) { comparisons[uri] = 'inconclusive'; continue; }
    const current = values[0];
    if (current.state === 'source changed') comparisons[uri] = 'changed';
    else if (current.state === 'original bytes fingerprinted' && validHash(current.sha256)) comparisons[uri] = current.sha256 === baseline.sha256 ? 'matched' : 'changed';
    else comparisons[uri] = 'inconclusive';
  }
  return comparisons;
}

// A missing, duplicated, or unrecognized result cannot establish that source
// metadata still matches the review snapshot.
export function normalizeSourceRechecks(files, results) {
  const grouped = new Map();
  for (const result of Array.isArray(results) ? results : []) {
    if (!result || typeof result.uri !== 'string') continue;
    const values = grouped.get(result.uri) || [];
    values.push(result.state); grouped.set(result.uri, values);
  }
  const recognized = new Set(['no metadata change observed', 'changed', 'unknown', 'unavailable']);
  return Object.fromEntries((files || []).map(file => {
    const uri = file.source.uri, values = grouped.get(uri) || [];
    return [uri, values.length === 1 && recognized.has(values[0]) ? values[0] : 'unknown'];
  }));
}
