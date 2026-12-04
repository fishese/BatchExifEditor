import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createReviewSnapshot } from '../src/review-snapshot.js';

test('snapshot reports a readable EXIF description without claiming other descriptions were checked', () => {
  const photo = { uri: 'caption', name: 'caption.jpg', size: 1, modified: 1, exifDescription: 'Existing caption', exifDescriptionState: 'reported' };
  const session = { description: 'New description' };
  const file = createReviewSnapshot([{ photo, session }], 'keep').files[0];
  assert.equal(file.exifDescription, 'Existing caption');
  assert.equal(file.exifDescriptionState, 'reported');
  assert.equal(file.proposedDescription, 'New description');
  assert.ok(file.warnings.some(warning => warning.includes('EXIF description exists')));
  const unknown = createReviewSnapshot([{ photo: { ...photo, exifDescription: null, exifDescriptionState: 'unreadable' }, session: null }], 'keep').files[0];
  assert.equal(unknown.exifDescription, null);
  assert.equal(unknown.exifDescriptionState, 'unreadable');
  assert.equal(unknown.proposedDescription, null);
  const older = createReviewSnapshot([{ photo: { uri: 'old' }, session: null }], 'keep').files[0];
  assert.equal(older.exifDescriptionState, 'not checked');
});

test('snapshot reports XMP default text and preserves uncertainty about alternative representations', () => {
  const photo = { uri: 'caption', name: 'caption.jpg', size: 1, modified: 1, xmpDescription: '珊瑚', xmpDescriptionState: 'reported', xmpDescriptionAlternatives: 2 };
  const file = createReviewSnapshot([{ photo, session: { description: 'New description' } }], 'keep').files[0];
  assert.equal(file.xmpDescription, '珊瑚'); assert.equal(file.xmpDescriptionState, 'reported'); assert.equal(file.xmpDescriptionAlternatives, 2);
  assert.match(file.warnings.join(' '), /XMP descriptions require reconciliation/);
  assert.equal(createReviewSnapshot([{ photo: { uri: 'old' }, session: null }], 'keep').files[0].xmpDescriptionState, 'not checked');
  const uncertain = createReviewSnapshot([{ photo: { ...photo, xmpDescription: null, xmpDescriptionState: 'needs review' }, session: {} }], 'keep').files[0];
  assert.equal(uncertain.xmpDescriptionState, 'needs review'); assert.equal(uncertain.xmpDescription, null);
});

test('snapshot freezes independent values and keeps unassigned GPS unchanged', () => {
  const photo = { uri: 'content://example/1', name: 'a.jpg', size: 1, modified: 1, gps: { latitude: 0, longitude: 1 }, companion: 'none found' };
  const session = { gps: { latitude: 0, longitude: 0 }, description: 'coral' };
  const draft = createReviewSnapshot([{ photo, session, corrected: '2024-01-01T00:00:00', assignment: 'dive' }], 'replace');
  assert.deepEqual(draft.files[0].proposedGps, { latitude: 0, longitude: 0 });
  assert.equal(draft.files[0].status, 'needs review');
  assert.equal(draft.files[0].originalTime, null);
  assert.throws(() => { draft.files[0].proposedGps.latitude = 2; });
  photo.gps.latitude = 8;
  assert.equal(draft.files[0].currentGps.latitude, 0);
  const unassigned = createReviewSnapshot([{ photo, session: null }], 'replace');
  assert.equal(unassigned.files[0].gpsAction, 'keep');
  assert.equal(unassigned.files[0].status, 'unassigned');
  assert.equal(unassigned.files[0].rename, 'keep');
  const reviewed = createReviewSnapshot([{ photo, session, baseline: '2024-01-01T00:00:00' }], 'keep').files[0];
  assert.equal(reviewed.originalTime, '2024-01-01T00:00:00');
  assert.equal(reviewed.baselineSource, 'user-confirmed for review');
  assert.equal(reviewed.status, 'needs review');
  assert.throws(() => createReviewSnapshot([], 'fill missing'));
});

test('snapshot flags duplicate estimated capture times and reports incomplete size totals', () => {
  const photo = (uri, size) => ({ uri, name: `${uri}.jpg`, size, companion: 'none found' });
  const session = { description: '' };
  const corrected = '2024-01-01T00:00:00';
  const snapshot = createReviewSnapshot([
    { photo: photo('a', 100), session, corrected },
    { photo: photo('b', -1), session, corrected: `${corrected}.000` },
    { photo: photo('c', 50), session: null, corrected },
  ], 'keep');
  assert.equal(snapshot.knownBytes, 150);
  assert.equal(snapshot.unknownSizes, 1);
  assert.deepEqual(snapshot.backup, { knownBytes: 100, unknownSizes: 1 });
  assert.match(snapshot.files[0].warnings.join(' '), /Multiple assigned photos/);
  assert.match(snapshot.files[1].warnings.join(' '), /Multiple assigned photos/);
  assert.doesNotMatch(snapshot.files[2].warnings.join(' '), /Multiple assigned photos/);
  assert.equal(createReviewSnapshot([{ photo: photo('a', Number.MAX_SAFE_INTEGER), session }, { photo: photo('b', 1), session }], 'keep').knownBytes, null);
});

test('draft space sums three copies and an allowance for each assigned photo', () => {
  const mib = 1024 * 1024;
  const snapshot = createReviewSnapshot([
    { photo: { size: 3 * mib }, session: {} },
    { photo: { size: 7 * mib }, session: {} },
    { photo: { size: 20 * mib }, session: null },
  ], 'keep');

  assert.deepEqual(snapshot.draftSpace, { knownBytes: 34 * mib, unknownSizes: 0 });
  assert.ok(Object.isFrozen(snapshot.draftSpace));
  assert.deepEqual(createReviewSnapshot([{ photo: { size: 20 * mib } }], 'keep').draftSpace,
    { knownBytes: 0, unknownSizes: 0 });
});

test('draft space marks assigned photos without a safe positive size and keeps the known subtotal', () => {
  const missingSizes = [undefined, -1, 0, 1.5, Number.MAX_SAFE_INTEGER + 1];
  const items = missingSizes.map(size => ({ photo: { size }, session: {} }));
  items.push({ photo: { size: 0 }, session: null });

  assert.deepEqual(createReviewSnapshot(items, 'keep').draftSpace,
    { knownBytes: 0, unknownSizes: missingSizes.length });
  items.push({ photo: { size: 1024 }, session: {} });
  assert.deepEqual(createReviewSnapshot(items, 'keep').draftSpace,
    { knownBytes: 2 * 1024 * 1024 + 3072, unknownSizes: missingSizes.length });
});

test('draft space reports overflow even when the source total and each individual allowance are representable', () => {
  const item = { photo: { size: 2 ** 50 }, session: {} };
  assert.ok(Number.isSafeInteger(createReviewSnapshot([item], 'keep').draftSpace.knownBytes));
  const snapshot = createReviewSnapshot([item, item, item], 'keep');
  assert.equal(snapshot.knownBytes, 3 * (2 ** 50));
  assert.deepEqual(snapshot.draftSpace, { knownBytes: null, unknownSizes: 0 });
});

test('snapshot reports differing EXIF digitized time without treating modification time as a capture conflict', () => {
  const photo = { uri: 'a', name: 'a.jpg', size: 10, modified: 1, companion: 'none found', captureTime: '2024:01:01 12:00:00', digitizedTime: '2024:01:01 12:01:00', modifiedTime: '2024:02:01 12:00:00', cameraMake: 'Example', cameraModel: 'Camera', imageWidth: 4000, imageHeight: 3000 };
  const item = createReviewSnapshot([{ photo, session: {} }], 'keep').files[0];
  assert.equal(item.digitizedTime, photo.digitizedTime);
  assert.equal(item.metadataModifiedTime, photo.modifiedTime);
  assert.deepEqual([item.cameraMake, item.cameraModel, item.imageWidth, item.imageHeight], ['Example', 'Camera', 4000, 3000]);
  assert.match(item.warnings.join(' '), /digitized time differs/);
  assert.doesNotMatch(item.warnings.join(' '), /modification time/);
});

test('snapshot copies reported provenance identifiers as review-only values', () => {
  const photo = { uri: 'a', name: 'current.jpg', size: 1, modified: 1, companion: 'none found', embeddedOriginalFileName: 'original.jpg', embeddedInitialJobId: 'first', embeddedLastAppliedJobId: 'last', provenance: 'detected' };
  const file = createReviewSnapshot([{ photo, session: {} }], 'keep').files[0];
  assert.deepEqual([file.reportedOriginalFileName, file.reportedInitialJobId, file.reportedLastAppliedJobId], ['original.jpg', 'first', 'last']);
  assert.equal(file.status, 'needs review');
});

test('snapshot shows invalid photo and session GPS warnings without inventing coordinates', () => {
  const photo = { uri: 'a', name: 'a.jpg', size: 1, modified: 1, companion: 'none found', gpsWarning: 'Existing GPS coordinates are incomplete or invalid' };
  const session = { gps: null, gpsWarning: 'Invalid coordinates; GPS unavailable' };
  const item = createReviewSnapshot([{ photo, session }], 'replace').files[0];
  assert.equal(item.gpsAction, 'keep');
  assert.equal(item.proposedGps, null);
  assert.match(item.warnings.join(' '), /Existing GPS coordinates are incomplete or invalid/);
  assert.match(item.warnings.join(' '), /Invalid coordinates; GPS unavailable/);
  assert.match(createReviewSnapshot([{ photo, session: null }], 'keep').files[0].warnings.join(' '), /Existing GPS coordinates/);
});

test('snapshot explains why replacing EXIF GPS keeps it when the assigned session lacks coordinates', () => {
  const gps = { latitude: -12, longitude: 45 };
  const photo = { gps };
  const [missing, invalid, unassigned] = createReviewSnapshot([
    { photo, session: {} },
    { photo, session: { gps: { latitude: 91, longitude: 0 } } },
    { photo, session: null },
  ], 'replace').files;
  for (const file of [missing, invalid]) {
    assert.equal(file.gpsAction, 'keep');
    assert.deepEqual(file.proposedGps, gps);
    assert.ok(file.warnings.includes('Assigned session has no usable coordinates'));
  }
  assert.ok(!unassigned.warnings.includes('Assigned session has no usable coordinates'));
  assert.ok(!createReviewSnapshot([{ photo, session: {} }], 'keep').files[0].warnings.includes('Assigned session has no usable coordinates'));
});

test('snapshot keeps rename estimates clearly provisional and unassigned files unchanged', () => {
  const photo = { uri: 'a', name: 'a.jpg', size: 10, modified: 1, companion: 'ORF candidate', companionName: 'a.ORF' };
  const estimate = { status: 'planned', jpeg: 'IMG_20240101_120000_002.jpg', raw: 'IMG_20240101_120000_002.ORF', collisionCount: 1 };
  const assigned = createReviewSnapshot([{ photo, session: {}, renameEstimate: estimate }], 'keep', { renameEnabled: true }).files[0];
  assert.match(assigned.rename, /\.jpg \+ .*\.ORF \(estimate\)/);
  assert.equal(assigned.companionName, 'a.ORF');
  assert.equal(assigned.renameCollisionCount, 1);
  assert.match(assigned.warnings.join(' '), /require verification/);
  const unassigned = createReviewSnapshot([{ photo, session: null, renameEstimate: estimate }], 'keep', { renameEnabled: true }).files[0];
  assert.equal(unassigned.rename, 'keep');
  assert.equal(unassigned.renameCollisionCount, 0);
  const disabled = createReviewSnapshot([{ photo, session: {}, renameEstimate: estimate }], 'keep').files[0];
  assert.equal(disabled.rename, 'keep');
  assert.equal(disabled.renameCollisionCount, 0);
  const unchanged = createReviewSnapshot([{ photo, session: {}, renameEstimate: { status: 'unchanged', jpeg: photo.name, raw: photo.companionName } }], 'keep', { renameEnabled: true }).files[0];
  assert.equal(unchanged.rename, 'keep (current names match the estimate)');
  assert.equal(unchanged.renameCollisionCount, 0);
});

test('snapshot requires an explicit DST overlap selection and confirmed zone', () => {
  const photo = { uri: 'content://example/1', name: 'a.jpg', size: 1, modified: 1, companion: 'none found' };
  const zoneResolution = { status: 'ambiguous', candidates: [{ epochMillis: 1730622600000, offsetMinutes: -420 }, { epochMillis: 1730626200000, offsetMinutes: -480 }] };
  const item = { photo, session: { description: '' }, corrected: '2024-11-03T01:30:00', zoneResolution };
  assert.equal(createReviewSnapshot([item], 'keep', { zoneConfirmed: true, mtimeEnabled: true }).files[0].proposedOffset, null);
  assert.equal(createReviewSnapshot([{ ...item, chosenInstant: 1730626200000 }], 'keep', { zoneConfirmed: false, mtimeEnabled: true }).files[0].proposedOffset, null);
  assert.equal(createReviewSnapshot([{ ...item, chosenInstant: 1730626200000, zoneConfirmed: false }], 'keep', { zoneConfirmed: true, mtimeEnabled: true }).files[0].proposedOffset, null);
  assert.equal(createReviewSnapshot([{ ...item, chosenInstant: 1730626200000, zoneConfirmed: true }], 'keep', { zoneConfirmed: false, mtimeEnabled: true }).files[0].proposedOffset, '-08:00');
  const resolved = createReviewSnapshot([{ ...item, chosenInstant: 1730626200000 }], 'keep', { zoneConfirmed: true, mtimeEnabled: true }).files[0];
  assert.equal(resolved.proposedOffset, '-08:00');
  assert.equal(resolved.mtime, '2024-11-03T09:30:00.000Z');
  const unassigned = createReviewSnapshot([{ ...item, session: null, chosenInstant: 1730626200000 }], 'keep', { zoneConfirmed: true, mtimeEnabled: true }).files[0];
  assert.equal(unassigned.proposedOffset, null);
  assert.equal(unassigned.offsetAction, 'keep');
  assert.equal(unassigned.mtime, 'keep');
});

test('snapshot identifies equivalent fractional capture times without merging nearby or invalid times', () => {
  const corrected = '2024-01-01T00:00:00';
  const items = [
    { corrected: `${corrected}.1` },
    { corrected: `${corrected}.100000000` },
    { corrected: `${corrected}.100000001` },
    { corrected: `${corrected}.100000002` },
    { corrected: `${corrected}.100000002`, unassigned: true },
    { corrected: 'unknown' },
    { corrected: 'unknown' },
  ].map(({ corrected, unassigned }, index) => ({
    photo: { uri: String(index) },
    session: unassigned ? null : {},
    corrected,
  }));
  const snapshot = createReviewSnapshot(items, 'keep');
  const hasDuplicateWarning = file => file.warnings.some(warning => warning.startsWith('Multiple assigned photos'));
  assert.deepEqual(snapshot.files.map(hasDuplicateWarning), [true, true, false, false, false, false, false]);
});

test('snapshot suppresses generic missing-EXIF/unverified baseline warnings when allowMissingExif is enabled', () => {
  const photo = { uri: 'a', name: 'no-exif.jpg', size: 100, modified: 1, companion: 'none found', exifOffset: '+08:00' };
  const session = { description: 'Dive 1' };
  const strict = createReviewSnapshot([{ photo, session, corrected: '2025-07-14T09:00:00' }], 'keep').files[0];
  assert.equal(strict.missingExifCaptureTime, true);
  assert.ok(strict.warnings.some(w => w.includes('Photo provenance and original baseline are unverified')));
  assert.ok(strict.warnings.some(w => w.includes('Existing EXIF offset requires')));
  const relaxed = createReviewSnapshot([{ photo, session, corrected: '2025-07-14T09:00:00' }], 'keep', { allowMissingExif: true }).files[0];
  assert.equal(relaxed.missingExifCaptureTime, true);
  assert.equal(relaxed.warnings.length, 0);
});

