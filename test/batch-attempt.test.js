import test from 'node:test';
import assert from 'node:assert/strict';
import { batchAttemptReasonText, canReviewSavedBatch, describeSavedAttempt, formatApplyConfirmation, preflightStopText, validateBatchResult } from '../src/batch-attempt.js';

const photos = [{ reviewId: 'photo-a', state: 'PENDING' }];
const saved = { attemptState: 'NEEDS_REVIEW', attemptPhase: 'PREFLIGHT', attemptReason: 'SOURCE_ACCESS_UNAVAILABLE', attemptReviewId: 'photo-a', photos };

test('an unreadable saved attempt shows a warning and cannot be retried', () => {
  const available = { available: true, photos: [{ reviewId: 'photo-a', state: 'PENDING' }, { reviewId: 'photo-b', state: 'COMMITTED' }] };
  const unavailableAttempt = { ...available, attemptRecordStatus: 'UNAVAILABLE' };
  assert.equal(canReviewSavedBatch(available), true);
  assert.equal(canReviewSavedBatch(unavailableAttempt), false);
  assert.match(describeSavedAttempt(unavailableAttempt), /last attempt record could not be verified/);
  const inconsistentAttempt = { ...saved, ...unavailableAttempt };
  assert.equal(canReviewSavedBatch(inconsistentAttempt), false);
  assert.equal(describeSavedAttempt(inconsistentAttempt), describeSavedAttempt(unavailableAttempt));
  for (const attemptRecordStatus of [null, '', 'UNKNOWN']) {
    assert.equal(canReviewSavedBatch({ ...available, attemptRecordStatus }), false);
  }
  assert.equal(describeSavedAttempt(available), '');
});

test('saved preflight reasons describe the failed check and scope no writes to the last attempt', () => {
  assert.match(describeSavedAttempt(saved), /^No photo writes started in the last attempt\. The app could not access this photo/);
  for (const state of ['COMMITTED', 'COMMITTED_RESULT_MISSING', 'EDITED_CLEANUP_INTERRUPTED', 'EDITED_BACKUP_REMOVED']) {
    assert.match(describeSavedAttempt({ ...saved, photos: [...photos, { reviewId: 'photo-b', state }] }), /Earlier completed edits are shown below/);
  }
  assert.doesNotMatch(describeSavedAttempt(saved), /Earlier completed edits/);
});

test('saved attempts without a recognized preflight reason use conservative status text', () => {
  const fallback = 'The last attempt stopped and needs review.';
  for (const attemptReason of [undefined, 'PROCESSING_FAILED', 'RESULT_RECORD_UNVERIFIED', 'content://provider/photo', '__proto__']) {
    assert.equal(describeSavedAttempt({ ...saved, attemptReason }), fallback);
  }
  assert.equal(describeSavedAttempt({ ...saved, attemptReviewId: 'another-photo' }), fallback);
  assert.doesNotMatch(describeSavedAttempt({ ...saved, attemptState: 'NEEDS_RECOVERY' }), /No photo writes/);
  assert.match(describeSavedAttempt({ ...saved, attemptState: 'STARTED' }), /did not finish recording/);
});

test('processing reasons advise checking recovery while leaving possible earlier writes open', () => {
  const message = describeSavedAttempt({ ...saved, attemptState: 'NEEDS_RECOVERY', attemptPhase: 'PROCESSING', attemptReason: 'RESULT_RECORD_UNVERIFIED' });
  assert.match(message, /could not verify the saved result/);
  assert.match(message, /Check the saved batch and the photo’s write record if there is one/);
  assert.doesNotMatch(message, /No photo writes/);
  assert.equal(batchAttemptReasonText('unexpected provider details'), '');
});

const reviewed = ['photo-a', 'photo-b', 'photo-c'].map(reviewId => ({ reviewId }));
const first = { reviewId: 'photo-a', status: 'COMMITTED' };
const second = { reviewId: 'photo-b', status: 'NO_CHANGE' };
const third = { reviewId: 'photo-c', status: 'ALREADY_COMMITTED' };
const resolved = (items, cancelled = false) => ({ items, cancelled });

test('insufficient storage is actionable in live and saved results without changing recovery status', () => {
  const reason = 'INSUFFICIENT_STORAGE';
  const preflightStop = { reviewId: 'photo-a', reason };
  assert.deepEqual(validateBatchResult({ ...resolved([]), preflightStop }, reviewed),
    { kind: 'PREFLIGHT_STOP', items: [], preflightStop });
  assert.match(describeSavedAttempt({ ...saved, attemptReason: reason }), /No photo writes started in the last attempt.*Free up space/);

  const failed = { reviewId: 'photo-b', status: 'NEEDS_RECOVERY', reason };
  assert.deepEqual(validateBatchResult(resolved([first, failed]), reviewed),
    { kind: 'NEEDS_RECOVERY', items: [first, failed], preflightStop: null });
  const processing = describeSavedAttempt({ ...saved, attemptState: 'NEEDS_RECOVERY', attemptPhase: 'PROCESSING', attemptReason: reason });
  assert.match(processing, /Free up space and check the saved batch and any photo write record/);
  assert.doesNotMatch(processing, /No photo writes/);
  assert.equal(validateBatchResult(resolved([{ ...first, reason }, second, third]), reviewed), null);
});

test('live preflight messages require an allowlisted reason, a reviewed photo and no processed items', () => {
  const preflightStop = { reviewId: 'photo-a', reason: 'SOURCE_UNVERIFIED' };
  const result = { ...resolved([]), preflightStop };
  assert.deepEqual(validateBatchResult(result, reviewed), { kind: 'PREFLIGHT_STOP', items: [], preflightStop });
  assert.match(preflightStopText(true), /before starting any photo writes\. Earlier completed edits/);
  for (const malformed of [
    { ...result, items: [first] },
    { ...result, cancelled: true },
    { ...result, preflightStop: null },
    { ...result, preflightStop: 'SOURCE_UNVERIFIED' },
    { ...result, preflightStop: { ...preflightStop, reviewId: 'unreviewed' } },
    ...[undefined, 'PROCESSING_FAILED', 'RESULT_RECORD_UNVERIFIED', 'unexpected provider details']
      .map(reason => ({ ...result, preflightStop: { ...preflightStop, reason } })),
  ]) {
    assert.equal(validateBatchResult(malformed, reviewed), null);
  }
});

test('live batch completion requires one valid result per photo in review order', () => {
  const items = [{ ...first, gallery: 'SCANNED', backupRemoved: true, mtime: 'UPDATED' }, { ...second, mtime: 'UNCHANGED' }, { ...third, backupRemoved: false, mtime: 'UNAVAILABLE' }];
  assert.deepEqual(validateBatchResult(resolved(items), reviewed), { kind: 'FINISHED', items, preflightStop: null });
  for (const malformed of [
    undefined, null, [], {}, { cancelled: false }, { items }, { items, cancelled: 0 },
    { cancelled: false, items: {} }, resolved([]), resolved([first]), resolved([first, second, null]),
    resolved([first, second, { ...third, status: 'unexpected' }]),
    resolved([first, second, { ...third, reviewId: 'photo-a' }]),
    resolved([first, second, { ...third, reviewId: 'unreviewed' }]),
    resolved([first, third, second]), resolved([first, second, third, third]),
    resolved([{ ...first, reason: 'PROCESSING_FAILED' }, second, third]),
    resolved([{ ...first, gallery: 'unexpected gallery result' }, second, third]),
    resolved([first, { ...second, gallery: 'SCANNED' }, third]),
    resolved([{ ...first, backupRemoved: 'yes' }, second, third]),
    resolved([first, { ...second, backupRemoved: true }, third]),
    resolved([{ ...first, mtime: 'BOGUS' }, second, third]),
  ]) {
    assert.equal(validateBatchResult(malformed, reviewed), null);
  }
  assert.equal(validateBatchResult(resolved(items), [reviewed[0], reviewed[0], reviewed[2]]), null);
});

test('saved batches remain reviewable when earlier photos already had backups removed', () => {
  const partiallyCleaned = {
    available: true,
    photos: [{ reviewId: 'photo-a', state: 'EDITED_BACKUP_REMOVED' }, { reviewId: 'photo-b', state: 'PENDING' }],
  };
  assert.equal(canReviewSavedBatch(partiallyCleaned), true);
  assert.equal(canReviewSavedBatch({ available: true, photos: [{ reviewId: 'photo-a', state: 'EDITED_BACKUP_REMOVED' }] }), false);
});

test('live processing failures keep earlier successes and accept older results without a reason', () => {
  const failed = { reviewId: 'photo-b', status: 'NEEDS_REVIEW', reason: 'RESULT_RECORD_UNVERIFIED' };
  const legacy = { reviewId: 'photo-c', status: 'NEEDS_RECOVERY' };
  const partial = [first, failed];
  assert.deepEqual(validateBatchResult(resolved(partial), reviewed), { kind: 'NEEDS_REVIEW', items: partial, preflightStop: null });
  assert.equal(validateBatchResult(resolved([first, second, legacy]), reviewed).kind, 'NEEDS_RECOVERY');
  assert.equal(validateBatchResult(resolved([first, failed, third]), reviewed), null);
  assert.equal(validateBatchResult(resolved([first, failed, legacy]), reviewed), null);
  assert.equal(validateBatchResult(resolved([first, { ...failed, reason: 'SOURCE_UNVERIFIED' }]), reviewed), null);
});

test('live cancellation accepts only a successful incomplete prefix, including an empty one', () => {
  for (const items of [[], [first], [first, second]]) {
    assert.deepEqual(validateBatchResult(resolved(items, true), reviewed), { kind: 'CANCELLED', items, preflightStop: null });
  }
  assert.equal(validateBatchResult(resolved([first, second, third], true), reviewed), null);
  assert.equal(validateBatchResult(resolved([first, third], true), reviewed), null);
  assert.equal(validateBatchResult(resolved([first, { ...second, status: 'NEEDS_RECOVERY' }], true), reviewed), null);
});

test('apply confirmation formats concise bulleted lines with conditional details', () => {
  const retained = formatApplyConfirmation([
    { reviewId: 'a', gpsAction: 'keep', warnings: [] },
    { reviewId: 'b', gpsAction: 'replace', warnings: ['MakerNote'], batchState: 'PENDING' },
  ], { autoCleanupBackup: false });
  const retainedLines = retained.split('\n');
  assert.equal(retainedLines[0], 'Apply reviewed edits to 2 photo(s)?');
  assert.equal(retainedLines[1], '');
  assert.match(retained, /• 1 metadata warning\(s\) in this review\./);
  assert.match(retained, /• EXIF GPS updates may leave older values in other location tags\./);
  assert.match(retained, /• Filenames stay unchanged \(JPEG & ORF\)\./);
  assert.match(retained, /• File modified times may update on save \(no mtime fix\)\./);
  assert.match(retained, /• Backups stay in this app until removed\./);
  assert.doesNotMatch(retained, /already completed/);

  const autoClean = formatApplyConfirmation([
    { reviewId: 'a', gpsAction: 'keep', batchState: 'COMMITTED' },
    { reviewId: 'b', gpsAction: 'keep', batchState: 'PENDING' },
  ], { autoCleanupBackup: true });
  assert.match(autoClean, /• 1 photo\(s\) already completed \(will be rechecked\)\./);
  assert.match(autoClean, /• Backups are removed after each verified edit \(cannot restore\)\./);
  assert.doesNotMatch(autoClean, /EXIF GPS updates/);
  assert.doesNotMatch(autoClean, /metadata warning/);

  const withRenameAndMtime = formatApplyConfirmation([
    { reviewId: 'a', gpsAction: 'keep', batchState: 'PENDING' },
  ], { autoCleanupBackup: false, renameSummary: { jpegCount: 3, orfCount: 2 }, mtimeEnabled: true });
  assert.match(withRenameAndMtime, /• Rename 3 JPEG\(s\) \+ 2 ORF\(s\) after verified edits \(can revert\)\./);
  assert.match(withRenameAndMtime, /• File modified times will update to corrected capture times \(where supported\)\./);
});
