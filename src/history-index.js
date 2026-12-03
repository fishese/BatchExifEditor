const DATABASE = 'pme-history-v1';
const STORE = 'baselines';

// Read-only API for a future post-verification writer. No insertion or baseline
// reconstruction is exposed here; an empty database says nothing about photos.
export function openHistoryIndex(indexedDb = indexedDB) {
  return new Promise((resolve, reject) => {
    const request = indexedDb.open(DATABASE, 1);
    request.onupgradeneeded = () => {
      const store = request.result.createObjectStore(STORE, { keyPath: 'id' });
      store.createIndex('codedSha256', 'codedSha256', { unique: false });
    };
    request.onerror = () => reject(request.error || new Error('History unavailable'));
    request.onsuccess = () => {
      const db = request.result;
      function query(action) {
        return new Promise((ok, fail) => {
          const tx = db.transaction(STORE, 'readonly');
          const req = action(tx.objectStore(STORE));
          req.onsuccess = () => ok(req.result);
          req.onerror = () => fail(req.error || new Error('History unavailable'));
        });
      }
      resolve({ count: () => query(store => store.count()), find: sha => query(store => store.index('codedSha256').getAll(sha)), close: () => db.close() });
    };
  });
}

// Native history is produced and checked against committed journals by Android.
// Entries are hints only and never authorize a baseline or edit.
export function nativeHistoryIndex(plugin) {
  if (!plugin || typeof plugin.queryCommittedHistory !== 'function') throw new Error('History unavailable');
  return {
    async count() {
      const result = await plugin.queryCommittedHistory({});
      if (!Number.isSafeInteger(result?.count) || result.count < 0) throw new Error('History unavailable');
      return result.count;
    },
    async find(sha256) {
      if (!/^[a-f0-9]{64}$/.test(sha256 || '')) throw new Error('Invalid image fingerprint');
      const result = await plugin.queryCommittedHistory({ sha256 });
      if (!Array.isArray(result?.items) || result.items.some(item => !item || !/^[a-f0-9]{32}$/.test(item.id || '') || item.codedSha256 !== sha256))
        throw new Error('History unavailable');
      return result.items;
    },
    close() {},
  };
}