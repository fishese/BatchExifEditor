export function assignmentState(moves = {}) {
  return { moves, revision: null, undo: [], redo: [] };
}

function changeMove(moves, uri, value) {
  const next = { ...moves };
  if (value === undefined) delete next[uri];
  else next[uri] = value;
  return next;
}

// An absent move follows the current suggestion. An empty move is an explicit
// choice of Unassigned. Keep both states distinct in the timeline.
export function recordAssignment(state, revision, uri, after) {
  const before = state.moves[uri];
  if (before === after) return state;
  const undo = state.revision === revision ? state.undo : [];
  return { moves: changeMove(state.moves, uri, after), revision, undo: [...undo, { uri, before, after }], redo: [] };
}

export function nextAssignmentChange(state, revision, direction) {
  if (state.revision !== revision) return null;
  const entries = state[direction];
  return entries[entries.length - 1] ?? null;
}

export function replayAssignment(state, revision, direction, entry) {
  if (!entry || nextAssignmentChange(state, revision, direction) !== entry) return state;
  const undoing = direction === 'undo';
  const { uri, before, after } = entry;
  if (state.moves[uri] !== (undoing ? after : before)) return state;
  return {
    moves: changeMove(state.moves, uri, undoing ? before : after),
    revision,
    undo: undoing ? state.undo.slice(0, -1) : [...state.undo, entry],
    redo: undoing ? [...state.redo, entry] : state.redo.slice(0, -1),
  };
}
