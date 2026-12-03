export function draftInventorySnapshot(result, previousItems = []) {
  const available = Array.isArray(result?.items);
  const status = result?.timestampEvidenceStatus;
  let timestampEvidenceStatus = 'STORAGE_UNTRUSTED';
  if (status === 'TIMESTAMP_EVIDENCE_REQUIRES_REVIEW') {
    timestampEvidenceStatus = status;
  } else if (available && (status === 'CLEAR' || status === undefined)) {
    timestampEvidenceStatus = status ?? null;
  }
  return { items: available ? result.items : previousItems, timestampEvidenceStatus };
}

export async function runDraftOperation(running, setWorking, operation) {
  if (running.current) return;
  running.current = true;
  setWorking(true);
  try { await operation(); }
  finally { running.current = false; setWorking(false); }
}

export function timestampEvidenceWarning({ timestampEvidenceStatus }) {
  switch (timestampEvidenceStatus) {
    case 'TIMESTAMP_EVIDENCE_REQUIRES_REVIEW':
      return 'Saved timestamp transaction evidence needs review. Keep the backups and private drafts.';
    case 'STORAGE_UNTRUSTED':
      return 'Could not verify private draft storage. Keep any backups and refresh saved drafts after other photo operations have finished.';
    default:
      return '';
  }
}
