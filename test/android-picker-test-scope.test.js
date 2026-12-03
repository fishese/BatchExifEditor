import assert from 'node:assert/strict';
import test from 'node:test';
import { isFixturePickerUri, isPhoneFixtureTree, orderedPhoneFixtureUris } from '../scripts/android-picker-test-scope.js';

const fixture = 'pme-phone-process-0123456789abcdef0123456789abcdef.jpg';
const media = id => `content://com.android.providers.media.documents/document/${id}`;
const external = id => `content://com.android.externalstorage.documents/document/${encodeURIComponent(id)}`;
const allowed = uri => isFixturePickerUri(uri, [fixture], 'testexif', ['42']);

test('grouped phone picker accepts only the recorded fixture row or exact primary test document', () => {
  assert.equal(allowed(media('image%3A42')), true);
  assert.equal(allowed(media('image:42')), true);
  assert.equal(allowed(external(`primary:testexif/${fixture}`)), true);
  assert.equal(allowed(media('image:43')), false);
  assert.equal(allowed(media('video:42')), false);
  assert.equal(allowed(external(`primary:testexif/unrelated-${fixture}`)), false);
});

test('phone picker rejects alternate paths, volumes and malformed provider IDs', () => {
  for (const id of [`primary:Pictures/${fixture}`, `primary:testexif-other/${fixture}`, `primary:testexif/../testexif/${fixture}`,
    `primary:testexif/nested/${fixture}`, `0123-ABCD:testexif/${fixture}`, `primary:testexif/${fixture.toUpperCase()}`]) {
    assert.equal(allowed(external(id)), false);
  }
  assert.equal(allowed(`${external(`primary:testexif/${fixture}`)}?query=1`), false);
  assert.equal(allowed(`${external(`primary:testexif/${fixture}`)}#fragment`), false);
  assert.equal(allowed('content://com.android.externalstorage.documents/document/%ff'), false);
  assert.equal(allowed('content://com.android.externalstorage.documents/tree/primary%3Atestexif/document/fake'), false);
  assert.equal(allowed('content://media/external/images/media/42'), false);
});

test('emulator mode still accepts media documents and only the authorized phone folder enables external documents', () => {
  assert.equal(isFixturePickerUri(media('image:42'), [fixture]), true);
  assert.equal(isFixturePickerUri(external(`primary:testexif/${fixture}`), [fixture]), false);
  assert.equal(isFixturePickerUri(external(`primary:testexif/${fixture}`), [fixture], 'Pictures'), false);
});

test('phone multi-select maps reversed and mixed provider results to fixture order', () => {
  const second = 'pme-phone-process-fedcba9876543210fedcba9876543210.jpg';
  const selectedFirst = media('image%3A42');
  const selectedSecond = external(`primary:testexif/${second}`);
  const order = uris => orderedPhoneFixtureUris(uris, [fixture, second], ['42', '43']);
  assert.deepEqual(order([selectedSecond, selectedFirst]), [selectedFirst, selectedSecond]);
  assert.equal(order([selectedFirst, external(`primary:testexif/${fixture}`)]), null);
  assert.equal(order([selectedFirst, selectedSecond, media('image%3A43')]), null);
  assert.equal(order([selectedFirst, selectedFirst]), null);
});

test('phone folder selection accepts only the exact primary tree and direct fixture documents', () => {
  const tree = 'content://com.android.externalstorage.documents/tree/primary%3Atestexif';
  const document = id => `${tree}/document/${encodeURIComponent(id)}`;
  const selected = document(`primary:testexif/${fixture}`);
  assert.equal(isPhoneFixtureTree(tree), true);
  assert.equal(isPhoneFixtureTree(selected, fixture), true);
  assert.equal(isPhoneFixtureTree(selected), false);
  assert.equal(isPhoneFixtureTree(tree, fixture), false);
  assert.equal(isPhoneFixtureTree(`${selected}?mode=write`, fixture), false);
  assert.equal(isPhoneFixtureTree(document(`primary:testexif/../testexif/${fixture}`), fixture), false);
  assert.equal(isPhoneFixtureTree(document(`primary:testexif/nested/${fixture}`), fixture), false);
  assert.equal(isPhoneFixtureTree(document('primary:testexif/unassigned.jpg'), 'unassigned.jpg'), false);
  assert.equal(isPhoneFixtureTree(selected.replace('primary%3Atestexif', 'primary%3APictures'), fixture), false);
});
