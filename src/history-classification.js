// A coded-image digest is never sufficient evidence to recover a baseline.
export function classifyHistory({ provenance, lookup, candidates = [] }) {
  if (provenance === 'invalid') return { status: 'needs review', candidates: [] };
  if (provenance === 'validated') return { status: 'embedded provenance', candidates: [] };
  if (provenance !== 'absent') return { status: 'unchecked', candidates: [] };
  if (lookup !== 'complete') return { status: 'unchecked', candidates: [] };
  if (candidates.length) return { status: 'possible prior edit — review', candidates: [...candidates] };
  return { status: 'no local match found', candidates: [] };
}
