import { classifyHistory } from './history-classification.js';

// Lazy lookup: the caller supplies an app-private candidate reader and an
// on-demand native hash function. A cache hit cannot authorize a future edit.
export async function lookupHistory({ provenance, count, fingerprint, find, signal, progress = () => {} }) {
  if (provenance !== 'absent') return classifyHistory({ provenance });
  if (signal?.aborted) return classifyHistory({ provenance, lookup: 'cancelled' });
  try {
    const total = await count();
    if (signal?.aborted || !Number.isSafeInteger(total) || total <= 0) return classifyHistory({ provenance, lookup: 'pending' });
    progress('checking');
    const result = await fingerprint(signal);
    if (signal?.aborted || result?.version !== 'jpeg-coded-image-v1' || !/^[a-f0-9]{64}$/.test(result.sha256 || '')) return classifyHistory({ provenance, lookup: 'cancelled' });
    const candidates = await find(result.sha256);
    if (signal?.aborted || !Array.isArray(candidates)) return classifyHistory({ provenance, lookup: 'cancelled' });
    return classifyHistory({ provenance, lookup: 'complete', candidates });
  } catch {
    return classifyHistory({ provenance, lookup: 'cancelled' });
  }
}
