import test from 'node:test';
import assert from 'node:assert/strict';
import { filterReviewFiles } from '../src/review-filter.js';

test('review filters select snapshot entries without changing their order or values', () => {
  const files = Object.freeze([
    Object.freeze({ status: 'needs review', currentTime: '2024', currentGps: { latitude: 0, longitude: 0 }, companion: 'ORF candidate', exifDescriptionState: 'reported', xmpDescriptionState: 'reported', renameCollisionCount: 1 }),
    Object.freeze({ status: 'unassigned', currentTime: null, currentGps: null, companion: 'none found', exifDescriptionState: 'not checked' }),
    Object.freeze({ status: 'needs review', currentTime: null, currentGps: null, companion: 'ambiguous ORF', exifDescriptionState: 'unreadable', xmpDescriptionState: 'no default text', renameCollisionCount: 0 }),
  ]);
  assert.deepEqual(filterReviewFiles(files, 'all'), files);
  assert.deepEqual(filterReviewFiles(files, 'assigned'), [files[0], files[2]]);
  assert.deepEqual(filterReviewFiles(files, 'unassigned'), [files[1]]);
  assert.deepEqual(filterReviewFiles(files, 'missing-time'), [files[1], files[2]]);
  assert.deepEqual(filterReviewFiles(files, 'existing-gps'), [files[0]]);
  assert.deepEqual(filterReviewFiles(files, 'raw-companion'), [files[0], files[2]]);
  assert.deepEqual(filterReviewFiles(files, 'rename-collision'), [files[0]]);
  assert.deepEqual(filterReviewFiles(files, 'exif-description'), [files[0]]);
  assert.deepEqual(filterReviewFiles(files, 'xmp-description'), [files[0], files[2]]);
  assert.throws(() => filterReviewFiles(files, 'unknown'));
});
