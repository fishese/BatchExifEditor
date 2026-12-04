const reasons = new Map([
  ['UNSUPPORTED_SOURCE', 'This photo’s storage location is unavailable for editing. To edit it, select a writable JPEG copy from the phone’s internal storage.'],
  ['SOURCE_ACCESS_UNAVAILABLE', 'The app could not access this photo. Check that it is still available and that the app has permission to open it.'],
  ['SOURCE_UNVERIFIED', 'The app could not verify this photo against the reviewed version. Check the photo and review it again before editing.'],
  ['DUPLICATE_SOURCE', 'More than one entry refers to the same photo. Review the selection before editing.'],
  ['DRAFT_UNVERIFIED', 'The app could not verify the saved draft against the confirmed review. Check the draft before editing.'],
  ['WRITE_RECORD_REVIEW', 'Check the photo’s write record before trying again.'],
  ['RESULT_RECORD_UNVERIFIED', 'The app could not verify the saved result. Check the saved batch and the photo’s write record if there is one.'],
  ['CHECK_FAILED', 'The app could not finish checking the batch. Review the affected photo before trying again.'],
  ['PROCESSING_FAILED', 'The app could not finish processing the photo. Check its write record before trying again.'],
  ['INSUFFICIENT_STORAGE', 'The device reported insufficient storage. Free up space and check the saved batch and any photo write record before trying again.'],
]);

const preflightReasons = new Set(['UNSUPPORTED_SOURCE', 'SOURCE_ACCESS_UNAVAILABLE', 'SOURCE_UNVERIFIED',
  'DUPLICATE_SOURCE', 'DRAFT_UNVERIFIED', 'WRITE_RECORD_REVIEW', 'CHECK_FAILED', 'INSUFFICIENT_STORAGE']);
const reviewStates = new Set(['NEEDS_REVIEW', 'NEEDS_RECOVERY']);
const editedStatuses = new Set(['COMMITTED', 'ALREADY_COMMITTED']);
const itemStatuses = new Set([...editedStatuses, 'NO_CHANGE', ...reviewStates]);
const processingReasons = new Set(['RESULT_RECORD_UNVERIFIED', 'PROCESSING_FAILED', 'INSUFFICIENT_STORAGE']);
const galleryResults = new Set(['SCANNED', 'UNAVAILABLE', 'TIMED_OUT']);
const mtimeResults = new Set(['UPDATED', 'UNCHANGED', 'UNAVAILABLE']);
const mtimeEligibleStatuses = new Set([...editedStatuses, 'NO_CHANGE']);
const savedEditStates = new Set(['COMMITTED', 'COMMITTED_RESULT_MISSING', 'EDITED_CLEANUP_INTERRUPTED', 'EDITED_BACKUP_REMOVED']);
const remainingEditStates = new Set(['PENDING', 'COMMITTED_RESULT_MISSING']);
const reviewablePhotoStates = new Set([...remainingEditStates, 'COMMITTED', 'EDITED_BACKUP_REMOVED', 'NO_CHANGE']);
const attemptLabels = new Map([
  ['STARTED', 'The last attempt did not finish recording its result. Check each photo’s status before continuing.'],
  ['FINISHED', 'The last attempt finished.'],
  ['CANCELLED', 'The last attempt was stopped.'],
  ['NEEDS_REVIEW', 'The last attempt stopped and needs review.'],
  ['NEEDS_RECOVERY', 'The last attempt stopped and a photo needs its write record checked.'],
]);

export function formatApplyConfirmation(items, { autoCleanupBackup = false, renameSummary = null, mtimeEnabled = false } = {}) {
  const list = Array.isArray(items) ? items : [];
  const warningCount = list.reduce((total, item) => total + (item.warnings?.length || 0), 0);
  const completedCount = list.filter(item => item.batchState === 'COMMITTED' || item.batchState === 'NO_CHANGE').length;
  const gpsReplacing = list.some(item => item.gpsAction === 'replace' && item.batchState !== 'COMMITTED' && item.batchState !== 'NO_CHANGE' && item.status !== 'NO_CHANGE');
  const lines = [`Apply reviewed edits to ${list.length} photo(s)?`, ''];
  if (warningCount) lines.push(`• ${warningCount} metadata warning(s) in this review.`);
  if (completedCount) lines.push(`• ${completedCount} photo(s) already completed (will be rechecked).`);
  if (gpsReplacing) lines.push('• EXIF GPS updates may leave older values in other location tags.');
  if (renameSummary && renameSummary.jpegCount > 0) {
    lines.push(`• Rename ${renameSummary.jpegCount} JPEG(s)${renameSummary.orfCount ? ` + ${renameSummary.orfCount} ORF(s)` : ''} after verified edits (can revert).`);
  } else {
    lines.push('• Filenames stay unchanged (JPEG & ORF).');
  }
  lines.push(mtimeEnabled
    ? '• File modified times will update to corrected capture times (where supported).'
    : '• File modified times may update on save (no mtime fix).');
  lines.push('• Completed photos stay edited if a later photo fails.');
  lines.push(autoCleanupBackup
    ? '• Backups are removed after each verified edit (cannot restore).'
    : '• Backups stay in this app until removed.');
  return lines.join('\n');
}

export function batchAttemptReasonText(reason) {
  return reasons.get(reason) || '';
}

export function preflightStopText(earlierEdits, saved = false) {
  const stopped = saved ? 'No photo writes started in the last attempt.' : 'The batch stopped before starting any photo writes.';
  return earlierEdits ? stopped + ' Earlier completed edits are shown below.' : stopped;
}

export function describeSavedAttempt(batch) {
  if (batch.attemptRecordStatus === 'UNAVAILABLE') return 'The last attempt record could not be verified. Review the saved photo records below.';
  const { attemptState, attemptPhase, attemptReason, attemptReviewId, photos } = batch;
  if (!attemptState) return '';
  const photo = photos.find(item => item.reviewId === attemptReviewId);
  if (attemptState === 'NEEDS_REVIEW' && attemptPhase === 'PREFLIGHT' && photo && preflightReasons.has(attemptReason)) {
    return preflightStopText(photos.some(item => savedEditStates.has(item.state)), true) + ' ' + reasons.get(attemptReason);
  }
  const reason = reviewStates.has(attemptState) && attemptPhase === 'PROCESSING' ? batchAttemptReasonText(attemptReason) : '';
  return reason ? 'The last attempt stopped while processing the batch. ' + reason : attemptLabels.get(attemptState) || 'The last attempt needs review.';
}

export function canReviewSavedBatch(batch) {
  return !!batch?.available && !Object.hasOwn(batch, 'attemptRecordStatus') && !batch.timestampEvidenceStatus
    && Array.isArray(batch.photos)
    && batch.photos.some(photo => remainingEditStates.has(photo.state))
    && batch.photos.every(photo => reviewablePhotoStates.has(photo.state));
}

const isRecord = value => value !== null && typeof value === 'object' && !Array.isArray(value);

// Native processing follows confirmed review order and stops at the first failed item.
export function validateBatchResult(result, reviewed) {
  if (!isRecord(result) || typeof result.cancelled !== 'boolean' || !Array.isArray(result.items)
    || !Array.isArray(reviewed) || !reviewed.length || result.items.length > reviewed.length) return null;

  const ids = new Set();
  for (const item of reviewed) {
    if (typeof item?.reviewId !== 'string' || !item.reviewId || ids.has(item.reviewId)) return null;
    ids.add(item.reviewId);
  }

  if (Object.hasOwn(result, 'preflightStop')) {
    const stop = result.preflightStop;
    if (!isRecord(stop) || result.cancelled || result.items.length
      || !preflightReasons.has(stop.reason) || !ids.has(stop.reviewId)) return null;
    return { kind: 'PREFLIGHT_STOP', items: [], preflightStop: { reviewId: stop.reviewId, reason: stop.reason } };
  }

  let kind = result.cancelled ? 'CANCELLED' : 'FINISHED';
  for (const [index, item] of result.items.entries()) {
    if (!isRecord(item) || item.reviewId !== reviewed[index].reviewId || !itemStatuses.has(item.status)) return null;
    const failed = reviewStates.has(item.status);
    if (failed) {
      if (result.cancelled || index !== result.items.length - 1) return null;
      kind = item.status;
    }
    if (Object.hasOwn(item, 'reason') && (!failed || !processingReasons.has(item.reason))) return null;
    if (Object.hasOwn(item, 'gallery') && (!editedStatuses.has(item.status) || !galleryResults.has(item.gallery))) return null;
    if (Object.hasOwn(item, 'backupRemoved') && (!editedStatuses.has(item.status) || typeof item.backupRemoved !== 'boolean')) return null;
    if (Object.hasOwn(item, 'mtime') && (!mtimeEligibleStatuses.has(item.status) || !mtimeResults.has(item.mtime))) return null;
  }

  if (kind === 'FINISHED' && result.items.length !== reviewed.length) return null;
  if (kind === 'CANCELLED' && result.items.length === reviewed.length) return null;
  return { kind, items: result.items, preflightStop: null };
}
