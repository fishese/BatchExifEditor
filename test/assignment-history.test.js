import assert from 'node:assert/strict';
import test from 'node:test';
import { assignmentState, nextAssignmentChange, recordAssignment, replayAssignment } from '../src/assignment-history.js';

const revision = Symbol();
const first = 'content://example/first';
const second = 'content://example/second';
const replay = (state, direction) => replayAssignment(state, revision, direction, nextAssignmentChange(state, revision, direction));

test('undo and redo preserve explicit Unassigned, manual moves and automatic suggestions', () => {
  const initial = assignmentState({ [second]: 'other dive' });
  const assigned = recordAssignment(initial, revision, first, 'dive');
  const unassigned = recordAssignment(assigned, revision, first, '');
  const reset = recordAssignment(unassigned, revision, first, undefined);
  assert.deepEqual(reset.moves, initial.moves);
  const undoReset = replay(reset, 'undo');
  assert.equal(undoReset.moves[first], '');
  const undoUnassign = replay(undoReset, 'undo');
  assert.equal(undoUnassign.moves[first], 'dive');
  const undoAssign = replay(undoUnassign, 'undo');
  assert.deepEqual(undoAssign.moves, initial.moves);
  assert.equal(replay(undoAssign, 'redo').moves[first], 'dive');
  assert.equal(replay(replay(undoAssign, 'redo'), 'redo').moves[first], '');
  assert.deepEqual(replay(replay(replay(undoAssign, 'redo'), 'redo'), 'redo').moves, initial.moves);
});

test('a fresh manual change drops redo and an unchanged action leaves history intact', () => {
  const assigned = recordAssignment(assignmentState(), revision, first, 'dive');
  const undone = replay(assigned, 'undo');
  assert.equal(recordAssignment(undone, revision, first, undefined), undone);
  const edit = recordAssignment(undone, revision, second, 'new dive');
  assert.equal(nextAssignmentChange(edit, revision, 'redo'), null);
  assert.deepEqual(replay(edit, 'undo').moves, {});
});

test('an old timeline cannot restore assignments after the source or session revision changes', () => {
  const assigned = recordAssignment(assignmentState(), revision, first, 'removed dive');
  const stale = nextAssignmentChange(assigned, revision, 'undo');
  const rescanned = assignmentState({ [first]: '' });
  const newRevision = Symbol();
  assert.equal(nextAssignmentChange(assigned, newRevision, 'undo'), null);
  assert.equal(replayAssignment(rescanned, revision, 'undo', stale), rescanned);
  const edit = recordAssignment(assigned, newRevision, second, 'kept dive');
  const change = nextAssignmentChange(edit, newRevision, 'undo');
  assert.equal(change.uri, second);
  assert.equal(nextAssignmentChange(replayAssignment(edit, newRevision, 'undo', change), newRevision, 'undo'), null);
});
