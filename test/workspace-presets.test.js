import assert from 'node:assert/strict';
import test from 'node:test';
import { sessionKey } from '../src/session-identity.js';
import {
  applyWorkspaceToLoadedPhotos,
  defaultWorkspaceName,
  readWorkspaces,
  removeWorkspace,
  upsertWorkspace,
  workspaceProtectedFolderUris,
  workspaceProtectedPhotoUris,
  writeWorkspaces,
} from '../src/workspace-presets.js';

function memoryStorage() {
  const map = new Map();
  return {
    getItem: key => map.has(key) ? map.get(key) : null,
    setItem: (key, value) => map.set(key, String(value)),
    removeItem: key => map.delete(key),
  };
}

const diveA = { origin: { sourceType: 'manual', recordId: 'dive-a' }, site: 'Blue Corner', start: { localWallTime: '2026-02-23T09:00:00', basis: 'local_unverified' }, durationSeconds: 2700, gps: { latitude: 7.136, longitude: 134.221 }, description: 'Sharks' };
const diveB = { origin: { sourceType: 'manual', recordId: 'dive-b' }, site: 'German Channel', start: { localWallTime: '2026-02-23T13:30:00', basis: 'local_unverified' }, durationSeconds: 3000, gps: null, description: '' };

test('saves, updates, reads and removes session workspaces with manual photo assignments intact', () => {
  const storage = memoryStorage();
  const keyA = sessionKey(diveA), keyB = sessionKey(diveB);
  const snapshot = {
    sessions: [diveA, diveB],
    siteZone: 'Pacific/Palau',
    zoneSuggestions: { [keyB]: 'Pacific/Palau' },
    batch: {
      photoUris: ['content://pme/1', 'content://pme/2'],
      folder: 'Selected photos',
      selectionMode: 'files',
      sources: [{ uri: 'content://pme/1', size: 120, modified: 10 }, { uri: 'content://pme/2', size: 140, modified: 20 }],
      moves: { 'content://pme/1': keyB, 'content://pme/2': '' },
      offset: '45',
      sessionClockOverrides: { [keyA]: { context: JSON.stringify(diveA.start), value: '-15' } },
      gpsMode: 'keep',
      matchingMode: 'clock',
      batchGap: '25',
    },
  };
  const first = upsertWorkspace([], snapshot, { newId: 'ws-1', savedAt: '2026-12-04T08:00:00.000Z' });
  assert.equal(first.saved.name, 'Blue Corner +1');
  writeWorkspaces(storage, first.workspaces);

  const loaded = readWorkspaces(storage);
  assert.equal(loaded.length, 1);
  assert.deepEqual(loaded[0].batch.moves, { 'content://pme/1': keyB, 'content://pme/2': '' });
  assert.equal(loaded[0].siteZone, 'Pacific/Palau');

  // Updating an existing workspace keeps its ID and updates moves/name.
  const updatedSnapshot = {
    ...snapshot,
    batch: { ...snapshot.batch, moves: { 'content://pme/1': keyA, 'content://pme/2': keyB } },
  };
  const second = upsertWorkspace(loaded, updatedSnapshot, { id: 'ws-1', name: 'Palau Day 1' });
  assert.equal(second.workspaces.length, 1);
  assert.equal(second.saved.name, 'Palau Day 1');
  assert.deepEqual(second.saved.batch.moves, { 'content://pme/1': keyA, 'content://pme/2': keyB });

  assert.deepEqual(removeWorkspace(second.workspaces, 'ws-1'), []);
});

test('restoring a workspace onto loaded photos preserves matching manual moves and locks changed or flagged sources', () => {
  const keyA = sessionKey(diveA), keyB = sessionKey(diveB);
  const { saved } = upsertWorkspace([], {
    sessions: [diveA, diveB],
    siteZone: 'UTC',
    zoneSuggestions: {},
    batch: {
      photoUris: ['content://pme/1', 'content://pme/2', 'content://pme/3'],
      sources: [
        { uri: 'content://pme/1', size: 100, modified: 1 },
        { uri: 'content://pme/2', size: 200, modified: 2 },
        { uri: 'content://pme/3', size: 300, modified: 3 },
      ],
      moves: {
        'content://pme/1': keyB,
        'content://pme/2': keyA,
        'content://pme/3': keyB,
      },
      needsRescan: ['content://pme/3'],
      offset: '10',
      sessionClockOverrides: { [keyA]: { context: JSON.stringify(diveA.start), value: '30' } },
    },
  }, { newId: 'ws-test' });

  const photos = [
    { uri: 'content://pme/1', size: 100, modified: 1, metadataStatus: 'needs review' },
    { uri: 'content://pme/2', size: 205, modified: 2, metadataStatus: 'needs review' }, // size changed!
    { uri: 'content://pme/3', size: 300, modified: 3, metadataStatus: 'needs review' }, // needsRescan!
  ];
  const applied = applyWorkspaceToLoadedPhotos(saved, photos, new Set());
  assert.equal(applied.moves['content://pme/1'], keyB);
  assert.equal(applied.moves['content://pme/2'], '');
  assert.equal(applied.moves['content://pme/3'], '');
  assert.equal(applied.overrides[keyA]?.value, '30');
  assert.ok(applied.dropped >= 2);
});

test('protected URI helpers retain permissions referenced by other saved workspaces', () => {
  const { workspaces: one } = upsertWorkspace([], {
    sessions: [diveA],
    batch: { folderUri: 'content://tree/a', sources: [], moves: {} },
  }, { newId: 'a' });
  const { workspaces: both } = upsertWorkspace(one, {
    sessions: [diveB],
    batch: { photoUris: ['content://photo/1', 'content://photo/2'], sources: [], moves: {} },
  }, { newId: 'b' });

  assert.deepEqual([...workspaceProtectedFolderUris(both)], ['content://tree/a']);
  assert.deepEqual([...workspaceProtectedFolderUris(both, 'a')], []);
  assert.deepEqual([...workspaceProtectedPhotoUris(both)], ['content://photo/1', 'content://photo/2']);
  assert.deepEqual([...workspaceProtectedPhotoUris(both, 'b')], []);
  assert.equal(defaultWorkspaceName({ sessions: [], folder: 'primary:DCIM/Dive', index: 3 }), 'DCIM/Dive');
});
