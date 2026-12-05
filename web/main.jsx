import React, { useEffect, useMemo, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { importDiveFrame } from '../src/diveframe.js';
import { handleSessionJsonResult } from '../src/session-json-import.js';
import { Capacitor, registerPlugin } from '@capacitor/core';
import { estimateCameraError, exifWallTime, validatedAnchorClock, wallTimeNanoseconds } from '../src/time-and-assignment.js';
import { createReviewSnapshot } from '../src/review-snapshot.js';
import { filterReviewFiles } from '../src/review-filter.js';
import { alignWallTime, dayShiftForDates, filenameTimeEstimate, matchingSessionWallTime, relativeDayShift, suggestRelativeAssignment, suggestSequenceAssignments } from '../src/relative-matching.js';
import { alignPhotoToDiveStart, computeDiveStartAlignments, diveStartWallTime } from '../src/dive-time-alignment.js';
import { estimateRenames } from '../src/rename-estimates.js';
import { DEFAULT_RENAME_TEMPLATE, planRenames, RENAME_PRESETS, RENAME_TOKENS, validateRenameTemplate } from '../src/rename-plan.js';
import { sessionKey, removeSessionAssignments } from '../src/session-identity.js';
import { assignmentState, nextAssignmentChange, recordAssignment, replayAssignment } from '../src/assignment-history.js';
import { lockRescannedSources, restoreMoves } from '../src/resume-batch.js';
import { nativeHistoryIndex, openHistoryIndex } from '../src/history-index.js';
import { lookupHistory } from '../src/history-lookup.js';
import { editSession } from '../src/session-edit.js';
import { confirmBaseline, baselineForPhoto, embeddedBaselineForPhoto } from '../src/baseline-review.js';
import { duplicateDiffs, prepareSessionImport, replaceDuplicate } from '../src/import-reconciliation.js';
import { compareOriginalFingerprints, normalizeOriginalAccess, normalizeSourceRechecks } from '../src/original-recheck.js';
import { effectiveSessionZone, sessionZoneContext } from '../src/session-zones.js';
import { assignedCaptureTime, lockChangedSessionClockSources, restoreSessionClockOverrides, sessionClockSeconds, setSessionClockOverride } from '../src/session-clock.js';
import { getDeviceTimeZone, initialSiteZone, resolveWallTimeForPreview } from '../src/timezone.js';
import { draftRequest } from '../src/draft-request.js';
import { draftInventorySnapshot, runDraftOperation, timestampEvidenceWarning } from '../src/draft-inventory.js';
import { batchAttemptReasonText, canReviewSavedBatch, describeSavedAttempt, formatApplyConfirmation, preflightStopText, validateBatchResult } from '../src/batch-attempt.js';
import { acknowledgeSourceRescan, checkSourceMutationCanStart, createSourceMutation, observeSourceMutation, persistSelectionWithMutationLocks, readSourceMutation, sourceMutationUris, withSourceMutation } from '../src/source-mutations.js';
import { applyWorkspaceToLoadedPhotos, readWorkspaces, removeWorkspace, upsertWorkspace, workspaceProtectedFolderUris, workspaceProtectedPhotoUris, writeWorkspaces } from '../src/workspace-presets.js';
import { PhotoAssignmentDrag } from './photo-assignment-drag.jsx';
import iconUrl from '../public/icon.svg';
import './style.css';
const PhotoBrowser = registerPlugin('PhotoBrowser');
const gpsLabel = gps => gps ? `${gps.latitude.toFixed(6)}, ${gps.longitude.toFixed(6)}` : 'not available';
const originalAccessLabel = state => ({ 'original bytes fingerprinted': 'Original bytes read and fingerprinted', 'permission required': 'Permission or photo access needed', 'source changed': 'Source changed; rescan before review', 'source unknown': 'Source details unavailable; rescan or choose it again', unsupported: 'Original-byte access is not supported for this photo', unavailable: 'Photo or original-byte access unavailable' })[state] || 'Not checked';
const originalComparisonLabel = state => ({ matched: 'Bytes matched the previous fingerprint at recheck', changed: 'Bytes or source details changed; rescan before review', inconclusive: 'Could not compare this photo; check access and rescan' })[state] || '';
const bytesLabel = value => {
  if (!Number.isSafeInteger(value) || value < 0) return 'unavailable';
  if (value < 1024) return `${value} bytes`;
  const units = [[1024 ** 3, 'GiB'], [1024 ** 2, 'MiB'], [1024, 'KiB']];
  const [scale, unit] = units.find(([size]) => value >= size);
  return `${value} bytes (${(value / scale).toFixed(1)} ${unit})`;
};
const sumKnownBytes = (items, field) => items.reduce((total, item) => {
  const value = item[field];
  return total !== null && Number.isSafeInteger(value) && value >= 0 && total <= Number.MAX_SAFE_INTEGER - value ? total + value : null;
}, 0);
const offsetLabel = minutes => `UTC${minutes < 0 ? '-' : '+'}${String(Math.floor(Math.abs(minutes) / 60)).padStart(2, '0')}:${String(Math.abs(minutes) % 60).padStart(2, '0')}`;
const historyLabel = (photo, result) => photo.metadataStatus === 'unreadable' ? 'Metadata unreadable · history unchecked' : photo.provenance === 'detected' ? 'Embedded provenance detected · review required' : photo.provenance === 'invalid' ? 'Incomplete or unsupported XMP · review required' : result?.status === 'possible prior edit — review' ? 'Possible prior edit · review required' : result?.status === 'no local match found' ? 'No local match · history still uncertain' : 'Prior edit status unchecked';
function DraftSpaceEstimate({ estimate }) {
  const { knownBytes, unknownSizes } = estimate;
  if (knownBytes === 0 && unknownSizes === 0) return null;
  return <p>The app storage estimate for new drafts of assigned photos is{' '}
    <strong>{knownBytes === null ? 'too large to total' : knownBytes === 0 ? 'unavailable' : bytesLabel(knownBytes)}</strong>.
    {unknownSizes > 0 && <> The estimate excludes {unknownSizes} assigned {unknownSizes === 1 ? 'photo' : 'photos'} with unknown or unusable sizes.</>}
    {' '}The estimate allows up to three copies (backup, draft, and a temporary copy during EXIF repair) plus 2 MiB per photo; drafts are freed automatically after verified apply. Available space can change, and app quotas and existing drafts affect how much fits.
  </p>;
}

function DraftDetails({ result, renamePlan }) {
  const renameLabel = renamePlan?.status === 'planned'
    ? `${renamePlan.jpeg}${renamePlan.raw ? ` + ${renamePlan.raw}` : ''}`
    : 'keep existing';
  return <details><summary>View prepared changes</summary>
    <span>Original camera time: {result.original}{result.subseconds ? `.${result.subseconds}` : ''}</span>
    <span>Before this edit, capture time: {result.currentCaptureTimeState === 'reported' ? result.currentCaptureTime + (result.currentSubseconds ? '.' + result.currentSubseconds : '') : result.currentCaptureTimeState || 'unavailable'} · current offset: {result.currentOffsetState === 'reported' ? result.currentOffset : result.currentOffsetState || 'unavailable'}</span>
    <span>Prepared EXIF capture time: {result.corrected}{result.subseconds ? `.${result.subseconds}` : ''} · {result.zone} · {result.offset}</span>
    <span>Before this edit, EXIF GPS: {result.currentGpsState === 'reported' ? gpsLabel(result.currentGps) : result.currentGpsState || 'unavailable'}</span>
    <span>EXIF GPS: {result.gpsAction === 'replace' ? `Replace with ${gpsLabel(result.gps)}` : 'Keep existing'}</span>
    {result.gpsAction === 'replace' && <span>Other location fields may still show earlier values.</span>}
    <span>Before this edit, EXIF description: {result.currentExifDescriptionState === 'reported' ? result.currentExifDescription || '(empty)' : result.currentExifDescriptionState || 'unavailable'}</span>
    <span>Before this edit, XMP description: {result.currentXmpDescriptionState === 'reported' ? result.currentXmpDescription || '(empty)' : result.currentXmpDescriptionState || 'unavailable'}{result.currentXmpDescriptionAlternatives ? ` · ${result.currentXmpDescriptionAlternatives} language(s)` : ''}</span>
    <span>XMP description: {result.description == null ? 'Keep existing' : result.description}</span>
    <span>Filename: {renameLabel} · prepared copy: {bytesLabel(result.stagedSize)}</span>
  </details>;
}
const MAX_THUMBNAIL_CACHE = 300;
const THUMBNAIL_CACHE = new Map();
function cacheThumbnail(uri, data) {
  if (!uri || !data) return;
  if (THUMBNAIL_CACHE.has(uri)) THUMBNAIL_CACHE.delete(uri);
  else if (THUMBNAIL_CACHE.size >= MAX_THUMBNAIL_CACHE) {
    const oldest = THUMBNAIL_CACHE.keys().next().value;
    if (oldest !== undefined) THUMBNAIL_CACHE.delete(oldest);
  }
  THUMBNAIL_CACHE.set(uri, data);
}
function Thumbnail({ uri }) {
  const node = useRef(null);
  const [url, setUrl] = useState(() => THUMBNAIL_CACHE.get(uri) || '');
  useEffect(() => {
    const cached = THUMBNAIL_CACHE.get(uri);
    if (cached) {
      setUrl(cached);
      return;
    }
    setUrl('');
    let active = true;
    const observer = new IntersectionObserver(entries => {
      if (entries.some(entry => entry.isIntersecting)) {
        observer.disconnect();
        PhotoBrowser.thumbnail({ uri }).then(result => {
          if (result?.data) cacheThumbnail(uri, result.data);
          if (active && result?.data) setUrl(result.data);
        }).catch(() => {});
      }
    }, { rootMargin: '150px' });
    if (node.current) observer.observe(node.current);
    return () => { active = false; observer.disconnect(); };
  }, [uri]);
  return <span ref={node} className="thumbnail">{url ? <img src={url} alt="" draggable={false}/> : 'JPEG'}</span>;
}

const PHOTO_PAGE_SIZE = 96;
const REVIEW_PAGE_SIZE = 100;
function PageControls({ page, count, size, onChange, label }) {
  if (count <= size) return null;
  const pages = Math.ceil(count / size);
  return <div className="actions" aria-label={label}><span>Showing {page * size + 1}–{Math.min((page + 1) * size, count)} of {count}</span><button type="button" disabled={page === 0} onClick={() => onChange(page - 1)}>Previous</button><button type="button" disabled={page + 1 >= pages} onClick={() => onChange(page + 1)}>Next</button></div>;
}
function PagedRows({ items, label, render }) {
  const [requestedPage, setRequestedPage] = useState(0);
  const page = Math.min(requestedPage, Math.max(0, Math.ceil(items.length / REVIEW_PAGE_SIZE) - 1));
  return <><PageControls page={page} count={items.length} size={REVIEW_PAGE_SIZE} onChange={setRequestedPage} label={`${label} pages`}/><ul className="sessions">{items.slice(page * REVIEW_PAGE_SIZE, (page + 1) * REVIEW_PAGE_SIZE).map(render)}</ul></>;
}
function PhotoGrid({ items, selected, onSelect, label, canDrag, startDrag }) {
  const [requestedPage, setRequestedPage] = useState(0);
  const page = Math.min(requestedPage, Math.max(0, Math.ceil(items.length / PHOTO_PAGE_SIZE) - 1));
  const visible = items.slice(page * PHOTO_PAGE_SIZE, (page + 1) * PHOTO_PAGE_SIZE);
  return <>
    <PageControls page={page} count={items.length} size={PHOTO_PAGE_SIZE} onChange={setRequestedPage} label={`${label} photo pages`}/>
    <div className="photo-grid">{visible.map(({ photo, view }) => <div className="photo-card" key={photo.uri}>
      <button type="button" className="photo-tile" aria-label={`View details for ${photo.name}`} aria-pressed={selected === photo.uri} onClick={() => onSelect(photo.uri)}><Thumbnail uri={photo.uri}/><span title={photo.name}>{photo.name}</span></button>
      {canDrag(photo) && <span className="photo-drag-handle" aria-hidden="true" onPointerDown={event => startDrag(event, photo, view.chosen)} onContextMenu={event => event.preventDefault()}><span>⠿</span></span>}
    </div>)}</div>
  </>;
}

function App() {
  const deviceZone = getDeviceTimeZone();
  const [sessions, setSessions] = useState(() => {
    try { const saved = JSON.parse(localStorage.getItem('pme.sessions.v1') || '[]'); return Array.isArray(saved) ? saved : []; }
    catch { return []; }
  });
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [duplicateReviews, setDuplicateReviews] = useState([]);
  const [pendingImport, setPendingImport] = useState(null);
  const pendingImportRef = useRef(null);
  const [nativeImport, setNativeImport] = useState(null);
  const importStarting = useRef(false);
  const importSettling = useRef(false);
  const importRevision = useRef(0);
  const handledNativeImport = useRef(null);
  const [name, setName] = useState('');
  const [start, setStart] = useState('');
  const [duration, setDuration] = useState('');
  const [latitude, setLatitude] = useState('');
  const [longitude, setLongitude] = useState('');
  const [description, setDescription] = useState('');
  const [manual, setManual] = useState(false);
  const [editingKey, setEditingKey] = useState(null);
  const originalStart = useRef('');
  const [photos, setPhotos] = useState([]);
  const currentPhotos = useRef(photos);
  currentPhotos.current = photos;
  const ownSourceMutation = useRef(false);
  const pendingSourceMutation = useRef(null);
  const [rescanRequired, setRescanRequired] = useState(() => {
    try {
      pendingSourceMutation.current = readSourceMutation(localStorage);
      const batch = JSON.parse(localStorage.getItem('pme.batch.v1') || 'null');
      return new Set([...(Array.isArray(batch?.needsRescan) ? batch.needsRescan.filter(uri => typeof uri === 'string') : []),
        ...sourceMutationUris(pendingSourceMutation.current, batch?.sources || [])]);
    }
    catch { return new Set(); }
  });
  const rescanRequiredRef = useRef(rescanRequired);
  rescanRequiredRef.current = rescanRequired;
  const [orphanRaws, setOrphanRaws] = useState([]);
  const [occupiedNames, setOccupiedNames] = useState([]);
  const [folder, setFolder] = useState('');
  const [selectionMode, setSelectionMode] = useState('folder');
  const [activeFolderUri, setActiveFolderUri] = useState('');
  const [activePhotoUris, setActivePhotoUris] = useState([]);
  const [rememberedBatch, setRememberedBatch] = useState(() => { try { return JSON.parse(localStorage.getItem('pme.batch.v1') || 'null'); } catch { return null; } });
  const savedPhotoPermissions = useRef(Array.isArray(rememberedBatch?.photoUris) ? rememberedBatch.photoUris : []);
  const [workspaces, setWorkspaces] = useState(() => readWorkspaces(localStorage));
  const workspacesRef = useRef(workspaces);
  workspacesRef.current = workspaces;
  const [activeWorkspaceId, setActiveWorkspaceId] = useState(null);
  const [workspaceName, setWorkspaceName] = useState('');
  const [scanning, setScanning] = useState(false);
  const [updatingAccess, setUpdatingAccess] = useState(false);
  const [offset, setOffset] = useState('0');
  const [sessionClockOverrides, setSessionClockOverrides] = useState({});
  const clockResetRevision = useRef(0);
  const [anchorClock, setAnchorClock] = useState(null);
  const [datePairing, setDatePairing] = useState(null);
  const [anchorUri, setAnchorUri] = useState('');
  const [anchorActual, setAnchorActual] = useState('');
  const [confirmedLocal, setConfirmedLocal] = useState(false);
  const [siteZone, setSiteZone] = useState(() => initialSiteZone(deviceZone));
  const [confirmedZone, setConfirmedZone] = useState(false);
  const [confirmedZoneRevision, setConfirmedZoneRevision] = useState(null);
  const [zoneSuggestions, setZoneSuggestions] = useState(() => { try { const saved = JSON.parse(localStorage.getItem('pme.sessionZones.v1') || '{}'); return saved && typeof saved === 'object' && !Array.isArray(saved) ? saved : {}; } catch { return {}; } });
  const [zoneConfirmations, setZoneConfirmations] = useState({});
  const [assignments, setAssignments] = useState(assignmentState);
  const { moves } = assignments;
  function replaceMoves(next) {
    setAssignments(current => assignmentState(typeof next === 'function' ? next(current.moves) : next));
  }
  const [matchingMode, setMatchingMode] = useState('sequence');
  const [timeAlignMode, setTimeAlignMode] = useState('dive-start');
  const [batchGap, setBatchGap] = useState('');
  const [selectedPhotoUri, setSelectedPhotoUri] = useState('');
  const photoDetailRef = useRef(null);
  const [gpsMode, setGpsMode] = useState('replace');
  const [renameEnabled, setRenameEnabled] = useState(() => {
    try { return localStorage.getItem('pme.renameEnabled.v1') === 'true'; } catch { return false; }
  });
  const [renamePreset, setRenamePreset] = useState(() => {
    try {
      const saved = localStorage.getItem('pme.renamePreset.v1');
      return saved === 'custom' || RENAME_PRESETS.some(p => p.id === saved) ? saved : RENAME_PRESETS[0].id;
    } catch { return RENAME_PRESETS[0].id; }
  });
  const [customRenameTemplate, setCustomRenameTemplate] = useState(() => {
    try { return localStorage.getItem('pme.renameTemplate.v1') || DEFAULT_RENAME_TEMPLATE; } catch { return DEFAULT_RENAME_TEMPLATE; }
  });
  const activeRenameTemplate = renamePreset === 'custom'
    ? customRenameTemplate
    : (RENAME_PRESETS.find(p => p.id === renamePreset)?.template || DEFAULT_RENAME_TEMPLATE);
  const renameTemplateCheck = useMemo(() => validateRenameTemplate(activeRenameTemplate), [activeRenameTemplate]);
  function toggleRenameEnabled(checked) {
    setRenameEnabled(checked);
    try { localStorage.setItem('pme.renameEnabled.v1', checked ? 'true' : 'false'); } catch {}
  }
  function changeRenamePreset(next) {
    setRenamePreset(next);
    try { localStorage.setItem('pme.renamePreset.v1', next); } catch {}
    if (next === 'custom' && !customRenameTemplate.trim()) {
      setCustomRenameTemplate(DEFAULT_RENAME_TEMPLATE);
      try { localStorage.setItem('pme.renameTemplate.v1', DEFAULT_RENAME_TEMPLATE); } catch {}
    }
  }
  function changeCustomRenameTemplate(value) {
    setCustomRenameTemplate(value);
    try { localStorage.setItem('pme.renameTemplate.v1', value); } catch {}
  }
  const [renameResult, setRenameResult] = useState(null);
  const [renameHistory, setRenameHistory] = useState(null);
  const [allowMissingExif, setAllowMissingExif] = useState(() => {
    try { return localStorage.getItem('pme.allowMissingExif.v1') === 'true'; } catch { return false; }
  });
  function toggleAllowMissingExif(checked) {
    setAllowMissingExif(checked);
    try { localStorage.setItem('pme.allowMissingExif.v1', checked ? 'true' : 'false'); } catch {}
    if (snapshotRef.current) review({ allowMissingExif: checked });
  }
  const [snapshot, setSnapshot] = useState(null);
  const [reviewFilter, setReviewFilter] = useState('all');
  const [reviewPage, setReviewPage] = useState(0);
  const [anchorExpanded, setAnchorExpanded] = useState(false);
  const [rechecks, setRechecks] = useState({});
  const [originalChecks, setOriginalChecks] = useState({});
  const [originalComparisons, setOriginalComparisons] = useState({});
  const [checkingOriginal, setCheckingOriginal] = useState(false);
  const [cancellingOriginal, setCancellingOriginal] = useState(false);
  const [originalProgress, setOriginalProgress] = useState(null);
  const [storageHints, setStorageHints] = useState(null);
  const [draftInventory, setDraftInventory] = useState({ items: [], timestampEvidenceStatus: null });
  const draftItems = draftInventory.items;
  const draftStorageWarning = timestampEvidenceWarning(draftInventory);
  const [draftOutcomes, setDraftOutcomes] = useState({});
  const [localDraftWorking, setDraftWorking] = useState(false);
  const [checkingAllDrafts, setCheckingAllDrafts] = useState(false);
  const [cleaningIncomplete, setCleaningIncomplete] = useState(false);
  const [cleaningCompletedBackups, setCleaningCompletedBackups] = useState(false);
  const [quickStep, setQuickStep] = useState(null);
  const [draftProgress, setDraftProgress] = useState(null);
  const [draftMessage, setDraftMessage] = useState('');
  const [draftReopened, setDraftReopened] = useState({});
  const [batchSelection, setBatchSelection] = useState([]);
  const [batchReview, setBatchReview] = useState(null);
  const [writeAvailability, setWriteAvailability] = useState(null);
  const writeAvailable = writeAvailability?.enabled === true;
  const writeUnavailableReason = typeof writeAvailability?.reason === 'string' ? writeAvailability.reason.trim() : '';
  const [editNotificationsEnabled, setEditNotificationsEnabled] = useState(true);
  const ownBatchAwait = useRef(false);
  const [batchWriting, setBatchWriting] = useState(false);
  const draftWorking = localDraftWorking || batchWriting;
  const [batchStopping, setBatchStopping] = useState(false);
  const [batchProgress, setBatchProgress] = useState(0);
  const [batchTotal, setBatchTotal] = useState(0);
  const [batchResult, setBatchResult] = useState(null);
  const [batchHistory, setBatchHistory] = useState(null);
  const [autoCleanupBackup, setAutoCleanupBackup] = useState(() => {
    try { return localStorage.getItem('pme.autoCleanupBackup.v1') === 'true'; } catch { return false; }
  });
  function toggleAutoCleanupBackup(checked) {
    setAutoCleanupBackup(checked);
    try { localStorage.setItem('pme.autoCleanupBackup.v1', checked ? 'true' : 'false'); } catch {}
  }
  const batchWritingRef = useRef(false);
  const draftGeneration = useRef(0);
  const draftRunning = useRef(false);
  const draftOperationBusy = () => draftRunning.current || batchWritingRef.current;
  const draftCancel = useRef(false);
  const kickBatchSyncRef = useRef(null);
  useEffect(() => {
    if (!Capacitor.isNativePlatform()) return;
    let active = true, serviceManaged = false, polling = false, timer = null;
    PhotoBrowser.writeAvailability().then(result => {
      if (active) {
        setWriteAvailability(result);
        setEditNotificationsEnabled(result?.notificationsEnabled !== false);
      }
    }).catch(() => {});
    const shouldKeepPolling = () => batchWritingRef.current || ownBatchAwait.current || serviceManaged
      || ownSourceMutation.current || Boolean(pendingSourceMutation.current && !pendingSourceMutation.current.settled);
    const schedule = () => {
      if (!active || timer !== null || document.hidden || !shouldKeepPolling()) return;
      timer = setTimeout(() => { timer = null; sync(); }, 800);
    };
    const sync = async () => {
      if (polling || !active) return;
      polling = true;
      try {
        let requested = null;
        try { if (!ownSourceMutation.current) requested = readSourceMutation(localStorage); }
        catch { pendingSourceMutation.current = { invalid: true, fallback: true, uris: [] }; }
        const status = await PhotoBrowser.batchWriteStatus({ abandonMutationId: requested?.id });
        if (!active) return;
        try {
          pendingSourceMutation.current = observeSourceMutation(localStorage, requested, status, ownSourceMutation.current,
            invalidateOwnSourcePreview, currentPhotos.current);
        } catch { pendingSourceMutation.current = { invalid: true, fallback: true, uris: [] }; }
        if (status.running) {
          serviceManaged = true; batchWritingRef.current = true;
          setBatchWriting(true); setBatchStopping(status.stopping === true);
          setBatchProgress(status.completed || 0); setBatchTotal(status.total || 0);
          if (status.timedOut) setDraftMessage('Android ended foreground execution. The batch is stopping; check saved batches and write records.');
        } else if (serviceManaged && !ownBatchAwait.current) {
          serviceManaged = false; batchWritingRef.current = false;
          setBatchWriting(false); setBatchStopping(false);
          if (!draftRunning.current) setDraftMessage('The batch is no longer running. Check saved batches and write records for its recorded results.');
        }
      } catch { /* Older or unavailable bridge: saved records remain available. */ }
      finally {
        polling = false;
        schedule();
      }
    };
    const onVis = () => { if (!document.hidden) sync(); };
    kickBatchSyncRef.current = sync;
    sync();
    document.addEventListener('visibilitychange', onVis);
    return () => {
      active = false;
      kickBatchSyncRef.current = null;
      if (timer !== null) clearTimeout(timer);
      document.removeEventListener('visibilitychange', onVis);
    };
  }, []);
  const [history, setHistory] = useState({});
  const [baselines, setBaselines] = useState({});
  const [baselineDrafts, setBaselineDrafts] = useState({});
  const [baselineErrors, setBaselineErrors] = useState({});
  const [checkingHistory, setCheckingHistory] = useState(false);
  const [historyProgress, setHistoryProgress] = useState(null);
  const [zoneResults, setZoneResults] = useState({});
  const [zoneChoices, setZoneChoices] = useState({});
  const [mtimeEnabled, setMtimeEnabled] = useState(() => {
    try { return localStorage.getItem('pme.updateFileMtime.v1') === 'true'; } catch { return false; }
  });
  function toggleMtimeEnabled(checked) {
    setMtimeEnabled(checked);
    try { localStorage.setItem('pme.updateFileMtime.v1', checked ? 'true' : 'false'); } catch {}
  }
  const [resolvingZones, setResolvingZones] = useState(false);
  const zoneGeneration = useRef(0);
  const historyController = useRef(null);
  useEffect(() => { THUMBNAIL_CACHE.clear(); historyController.current?.abort(); setHistory({}); setBaselines({}); setBaselineDrafts({}); setBaselineErrors({}); }, [photos]);
  const snapshotRef = useRef(snapshot);
  const skipSnapshotCancelFor = useRef(null);
  const originalGeneration = useRef(0);
  const originalCancel = useRef(false);
  const originalRunning = useRef(false);
  const originalInFlight = useRef(false);
  const originalMode = useRef(null);
  snapshotRef.current = snapshot;
  useEffect(() => {
    if (skipSnapshotCancelFor.current && skipSnapshotCancelFor.current === snapshot) {
      skipSnapshotCancelFor.current = null;
      return;
    }
    originalGeneration.current++; setOriginalChecks({}); setOriginalComparisons({});
    if (Capacitor.isNativePlatform()) PhotoBrowser.cancelOriginalAccess().catch(() => {});
    draftGeneration.current++; setDraftOutcomes({}); setBatchSelection([]); setBatchReview(null);
    if (draftRunning.current && !batchWritingRef.current && !ownSourceMutation.current && Capacitor.isNativePlatform()) {
      draftCancel.current = true;
      PhotoBrowser.cancelDraftReview().catch(() => {});
    }
  }, [snapshot]);
  useEffect(() => {
    const invalidate = () => {
      originalGeneration.current++; setOriginalChecks({}); setOriginalComparisons({});
      if (originalRunning.current) setCancellingOriginal(true);
      draftGeneration.current++; draftCancel.current = true; setDraftOutcomes({}); setDraftReopened({}); setBatchSelection([]); setBatchReview(null); setBatchHistory(null);
      if (draftRunning.current && !batchWritingRef.current && !ownSourceMutation.current && Capacitor.isNativePlatform()) PhotoBrowser.cancelDraftReview().catch(() => {});
    };
    const clear = () => { if (document.hidden) invalidate(); };
    let active = true, listener;
    document.addEventListener('visibilitychange', clear);
    if (Capacitor.isNativePlatform()) PhotoBrowser.addListener('appPaused', invalidate).then(handle => { if (active) listener = handle; else handle.remove(); });
    return () => { active = false; listener?.remove(); document.removeEventListener('visibilitychange', clear); };
  }, []);
  useEffect(() => {
    if (!Capacitor.isNativePlatform()) return;
    let active = true;
    PhotoBrowser.listDraftReviews().then(result => {
      if (active) setDraftInventory(previous => draftInventorySnapshot(result, previous.items));
    }).catch(() => {
      if (active) setDraftInventory(previous => draftInventorySnapshot(null, previous.items));
    });
    return () => { active = false; };
  }, []);
  useEffect(() => {
    if (!Capacitor.isNativePlatform()) return;
    let active = true, listener;
    PhotoBrowser.addListener('originalCheckProgress', value => { if (active) setOriginalProgress(value); }).then(handle => { if (active) listener = handle; else handle.remove(); });
    return () => { active = false; listener?.remove(); };
  }, []);
  useEffect(() => { if (selectedPhotoUri) photoDetailRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' }); }, [selectedPhotoUri]);
  useEffect(() => { setSelectedPhotoUri(current => photos.some(photo => photo.uri === current) ? current : ''); }, [photos]);
  const sessionsRef = useRef(sessions);
  sessionsRef.current = sessions;
  useEffect(() => {
    try { localStorage.setItem('pme.sessions.v1', JSON.stringify(sessions)); }
    catch { setError('Could not save sessions on this device.'); }
  }, [sessions]);
  useEffect(() => { try { localStorage.setItem('pme.sessionZones.v1', JSON.stringify(zoneSuggestions)); } catch { setError('Could not save session timezone suggestions.'); } }, [zoneSuggestions]);
  useEffect(() => {
    if (!activeFolderUri && !activePhotoUris.length) return;
    const value = { ...(activeFolderUri ? { folderUri: activeFolderUri } : { photoUris: activePhotoUris }), sources: photos.map(p => ({ uri: p.uri, size: p.size, modified: p.modified })), moves, needsRescan: [...rescanRequired], offset, sessionClockOverrides, anchorClock, datePairing, gpsMode, renameEnabled, renamePreset, customRenameTemplate, mtimeEnabled, matchingMode, timeAlignMode, batchGap };
    try {
      setRememberedBatch(persistSelectionWithMutationLocks(localStorage, value));
      const current = new Set(activeFolderUri ? [] : activePhotoUris);
      const protectedPhotos = workspaceProtectedPhotoUris(workspacesRef.current);
      const noLongerUsed = savedPhotoPermissions.current.filter(uri => typeof uri === 'string' && uri.startsWith('content://') && !current.has(uri) && !protectedPhotos.has(uri));
      savedPhotoPermissions.current = activeFolderUri ? [] : activePhotoUris;
      if (noLongerUsed.length && Capacitor.isNativePlatform()) {
        setUpdatingAccess(true);
        PhotoBrowser.forgetPhotos({ uris: noLongerUsed }).catch(() => setError('Could not release some previously saved photo access.')).finally(() => setUpdatingAccess(false));
      }
    } catch { setError('Could not save the current photo session.'); }
  }, [activeFolderUri, activePhotoUris, photos, moves, rescanRequired, offset, sessionClockOverrides, anchorClock, datePairing, gpsMode, renameEnabled, renamePreset, customRenameTemplate, mtimeEnabled, matchingMode, timeAlignMode, batchGap]);
  function importText(text, nativeId = null) {
    if (pendingImportRef.current) throw new Error('Finish the current session import before importing another file.');
    if (nativeId && sessionsRef.current.some(session => session.origin?.sourceId === nativeId)) return true;
    const imported = importDiveFrame(text, nativeId || crypto.randomUUID());
    if (!imported.length) throw new Error('The import contains no sessions.');
    if (sessionsRef.current.length || nativeId) {
      const pending = { sessions: imported, nativeId };
      pendingImportRef.current = pending; setPendingImport(pending);
      setNotice(''); setError('');
      if (sessionsRef.current.length) return false;
      return applyImport(imported, 'replace', nativeId);
    }
    return applyImport(imported, 'replace');
  }
  function applyImport(imported, mode, nativeId) {
    const previous = sessionsRef.current;
    const result = prepareSessionImport(previous, imported, mode);
    let savedBatchText, clearedBatch;
    if (result.resetAssignments) {
      try {
        savedBatchText = localStorage.getItem('pme.batch.v1');
        const saved = JSON.parse(savedBatchText || 'null');
        if (saved && typeof saved === 'object' && !Array.isArray(saved)) {
          clearedBatch = { ...saved, moves: {}, sessionClockOverrides: {} };
          localStorage.setItem('pme.batch.v1', JSON.stringify(clearedBatch));
        }
      } catch { setError('Could not clear saved assignments. Sessions were not replaced.'); return false; }
    }
    if (nativeId) {
      try { localStorage.setItem('pme.sessions.v1', JSON.stringify(result.sessions)); }
      catch {
        if (clearedBatch) {
          try { localStorage.setItem('pme.batch.v1', savedBatchText); }
          catch { setError('Could not save imported sessions or restore saved assignments.'); return false; }
        }
        setError('Could not save imported sessions on this device.');
        return false;
      }
    }
    if (result.resetAssignments) {
      if (clearedBatch) setRememberedBatch(clearedBatch);
      clockResetRevision.current++;
      invalidateClockReview();
      setSessionClockOverrides({});
      replaceMoves({}); setZoneSuggestions({}); setZoneConfirmations({});
      setManual(false); setEditingKey(null);
    }
    setDuplicateReviews(duplicateDiffs(previous, result.duplicates));
    sessionsRef.current = result.sessions;
    setSessions(result.sessions);
    if (result.resetAssignments || result.sessions.length !== previous.length) { setConfirmedLocal(false); setConfirmedZone(false); }
    pendingImportRef.current = null; setPendingImport(null);
    setNotice(result.duplicates.length ? `${result.duplicates.length} duplicate record(s) skipped; existing sessions were kept.` : `${imported.length} session(s) ${mode === 'replace' && previous.length ? 'replaced the previous sessions' : 'imported'}.`);
    setError('');
    return true;
  }
  function replaceImported(diff) {
    const refreshed = duplicateDiffs(sessionsRef.current, [diff.incoming])[0];
    if (!refreshed) { setDuplicateReviews(old => old.filter(item => item.currentKey !== diff.currentKey)); setNotice('The existing session is no longer available.'); return; }
    if (refreshed.locallyEdited !== diff.locallyEdited || JSON.stringify(refreshed.changes) !== JSON.stringify(diff.changes)) {
      setDuplicateReviews(old => old.map(item => item.currentKey === diff.currentKey ? refreshed : item));
      setNotice('The existing session changed; review the updated differences before replacing it.'); return;
    }
    if (refreshed.locallyEdited && !window.confirm('Replace this session and discard its local edits?')) return;
    const next = replaceDuplicate(sessionsRef.current, refreshed);
    const replaced = sessionsRef.current.find((session, index) => next[index] !== session);
    if (replaced && !discardSessionClockOverride(replaced)) return;
    sessionsRef.current = next; setSessions(next);
    setDuplicateReviews(old => old.filter(item => item.currentKey !== diff.currentKey));
    setConfirmedLocal(false); setConfirmedZone(false);
    setNotice('Session replaced with the selected imported record. Confirm its time settings again.');
  }
  useEffect(() => {
    if (!Capacitor.isNativePlatform()) return;
    let active = true, listener;
    async function receive() {
      try { const result = await PhotoBrowser.readSharedImport(); if (active && result.text) importText(result.text); }
      catch (e) { if (active) setError(e.message || 'Unable to read the shared file.'); }
    }
    PhotoBrowser.addListener('sharedImport', receive).then(handle => { if (active) listener = handle; else handle.remove(); });
    receive();
    return () => { active = false; listener?.remove(); };
  }, []);
  useEffect(() => {
    if (!Capacitor.isNativePlatform()) return;
    let active = true, listener;
    PhotoBrowser.addListener('photoSelectionRecovered', result => {
      if (!active) return;
      setScanning(false);
      if (result.error) { setError(result.error); return; }
      try { applySelectedPhotos(result); }
      catch (e) { setError(e.message || 'Could not read the recovered photo selection.'); }
    }).then(handle => { if (active) listener = handle; else handle.remove(); });
    return () => { active = false; listener?.remove(); };
  }, []);
  async function importFile(event) {
    const file = event.target.files?.[0];
    if (!file) return;
    try {
      if (file.size > 5_000_000) throw new Error('The file is too large.');
      importText(await file.text());
    } catch (e) { setError(e.message || 'Unable to read this file.'); }
    event.target.value = '';
  }
  const hasNativeImport = Boolean(nativeImport);
  useEffect(() => {
    if (!Capacitor.isNativePlatform()) return;
    let active = true, polling = false;
    const poll = async () => {
      if (document.hidden || polling || importStarting.current || importSettling.current || pendingImportRef.current) return;
      polling = true;
      const revision = importRevision.current;
      try {
        const result = await PhotoBrowser.readSessionJson();
        if (!active || revision !== importRevision.current || pendingImportRef.current) return;
        setNativeImport(result.id ? { id: result.id, status: result.status } : null);
        if (!result.id) {
          handledNativeImport.current = null;
        } else if (handledNativeImport.current === result.id || handleSessionJsonResult(result, { importText, notice: setNotice, error: setError })) {
          await finishNativeImport(result.id);
        }
      } catch { if (active && revision === importRevision.current) setError('Could not check pending session import.'); }
      finally { polling = false; }
    };
    poll();
    const timer = hasNativeImport ? setInterval(poll, 800) : null;
    document.addEventListener('visibilitychange', poll);
    return () => { active = false; if (timer !== null) clearInterval(timer); document.removeEventListener('visibilitychange', poll); };
  }, [hasNativeImport]);
  async function selectSessionJson() {
    if (importStarting.current || importSettling.current || nativeImport || pendingImportRef.current) return;
    importRevision.current++;
    importStarting.current = true; setError('');
    try { setNativeImport(await PhotoBrowser.selectSessionJson()); }
    catch (failure) { setError(failure.message || 'Could not select session JSON.'); }
    finally { importStarting.current = false; }
  }
  async function finishNativeImport(id) {
    importRevision.current++;
    importSettling.current = true;
    handledNativeImport.current = id;
    try {
      await PhotoBrowser.closeSessionJson({ id });
      setNativeImport(current => current?.id === id ? null : current);
    } catch {
      setError('Could not close the pending session import. Try again.');
    } finally {
      importSettling.current = false;
    }
  }
  function finishImportChoice(mode) {
    const pending = pendingImportRef.current;
    if (!pending || importSettling.current) return;
    if (mode === 'cancel') {
      pendingImportRef.current = null; setPendingImport(null); setNotice('Import cancelled.');
    } else if (!applyImport(pending.sessions, mode, pending.nativeId)) {
      return;
    }
    if (pending.nativeId) finishNativeImport(pending.nativeId);
  }
  function beginSessionEdit(session = null) {
    setEditingKey(session ? sessionKey(session) : null);
    setName(session?.site || '');
    const local = session?.start?.localWallTime || '';
    setStart(local); originalStart.current = local;
    setDuration(session?.durationSeconds == null ? '' : String(session.durationSeconds / 60));
    setLatitude(session?.gps?.latitude == null ? '' : String(session.gps.latitude));
    setLongitude(session?.gps?.longitude == null ? '' : String(session.gps.longitude));
    setDescription(session?.description || ''); setError(''); setManual(true);
    requestAnimationFrame(() => document.getElementById('session-editor')?.scrollIntoView({ behavior: 'smooth', block: 'start' }));
  }
  function saveSession(event) {
    event.preventDefault();
    if (!name.trim()) { setError('Enter a session name.'); return; }
    const hasLat = latitude.trim() !== '', hasLon = longitude.trim() !== '';
    const lat = Number(latitude), lon = Number(longitude), minutes = Number(duration);
    if (hasLat !== hasLon || (hasLat && (!Number.isFinite(lat) || !Number.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180))) { setError('Enter both valid latitude and longitude, or leave both blank.'); return; }
    if (duration !== '' && (!Number.isFinite(minutes) || minutes < 0)) { setError('Duration must be zero or greater.'); return; }
    const nextGps = hasLat ? { latitude: lat, longitude: lon, source: 'manual' } : null;
    const nextDuration = duration === '' ? null : minutes * 60;
    const startChanged = start !== originalStart.current;
    if (editingKey) {
      const previous = sessionsRef.current.find(session => sessionKey(session) === editingKey);
      if (startChanged && previous && !discardSessionClockOverride(previous)) return;
      const updated = sessionsRef.current.map(session => {
        if (sessionKey(session) !== editingKey) return session;
        const gps = nextGps && session.gps?.latitude === lat && session.gps?.longitude === lon ? session.gps : nextGps;
        return editSession(session, { site: name.trim(), startChanged, localWallTime: start, durationSeconds: nextDuration, gps, description });
      });
      sessionsRef.current = updated; setSessions(updated);
    } else {
      const updated = [...sessionsRef.current, { origin: { sourceType: 'manual', recordId: crypto.randomUUID() }, site: name.trim(), start: { localWallTime: start || null, basis: start ? 'local_unverified' : 'unknown', confirmationState: 'unconfirmed' }, gps: nextGps, durationSeconds: nextDuration, description }];
      sessionsRef.current = updated; setSessions(updated);
    }
    setName(''); setStart(''); setDuration(''); setLatitude(''); setLongitude(''); setDescription(''); setManual(false); setEditingKey(null); setError(''); setConfirmedLocal(false); setConfirmedZone(false);
  }
  function removeSession(session) {
    if (!window.confirm('Remove this session from this device?')) return;
    if (!discardSessionClockOverride(session)) return;
    const key = sessionKey(session);
    const duplicateKey = JSON.stringify([session.origin.sourceType, session.origin.recordId]);
    const updated = sessionsRef.current.filter(item => sessionKey(item) !== key);
    sessionsRef.current = updated; setSessions(updated);
    if (editingKey === key) { setName(''); setStart(''); setDuration(''); setLatitude(''); setLongitude(''); setDescription(''); setManual(false); setEditingKey(null); }
    setDuplicateReviews(old => old.filter(item => item.currentKey !== duplicateKey));
    replaceMoves(old => removeSessionAssignments(old, key));
    setZoneSuggestions(old => Object.fromEntries(Object.entries(old).filter(([id]) => id !== key)));
    setZoneConfirmations(old => Object.fromEntries(Object.entries(old).filter(([id]) => id !== key)));
    setConfirmedLocal(false); setConfirmedZone(false);
  }
  function discardSessionClockOverride(session) {
    const key = sessionKey(session);
    try {
      const saved = JSON.parse(localStorage.getItem('pme.batch.v1') || 'null');
      if (saved?.sessionClockOverrides && Object.prototype.hasOwnProperty.call(saved.sessionClockOverrides, key)) {
        const next = { ...saved, sessionClockOverrides: setSessionClockOverride(saved.sessionClockOverrides, session, '') };
        localStorage.setItem('pme.batch.v1', JSON.stringify(next));
        setRememberedBatch(next);
      }
    } catch { setError('Could not clear the saved session clock override.'); return false; }
    clockResetRevision.current++;
    invalidateClockReview();
    setSessionClockOverrides(old => Object.prototype.hasOwnProperty.call(old, key) ? setSessionClockOverride(old, session, '') : old);
    return true;
  }
  function changeSiteZone(value) {
    setSiteZone(value);
    setConfirmedZone(false);
    try { localStorage.setItem('pme.preferredZone', value); } catch {}
  }
  function setSessionZoneConfirmation(session, checked) {
    const key = sessionKey(session), zone = typeof zoneSuggestions[key] === 'string' ? zoneSuggestions[key].trim() : '';
    if (checked) {
      try { if (!zone) throw new Error(); new Intl.DateTimeFormat('en', { timeZone: zone }); }
      catch { setError('Enter a valid IANA timezone for this session.'); return; }
      setZoneConfirmations(old => ({ ...old, [key]: { zone, context: sessionZoneContext(session), revision: zoneBatchRevision } }));
      setError('');
    } else setZoneConfirmations(old => Object.fromEntries(Object.entries(old).filter(([id]) => id !== key)));
  }
  function setSessionZoneSuggestion(session, value) {
    const key = sessionKey(session);
    setZoneSuggestions(old => value === '' ? Object.fromEntries(Object.entries(old).filter(([id]) => id !== key)) : { ...old, [key]: value });
    setZoneConfirmations(old => Object.fromEntries(Object.entries(old).filter(([id]) => id !== key)));
  }
  async function chooseFolder() {
    if (updatingAccess) return;
    if (!Capacitor.isNativePlatform()) { setError('Folder scanning is available in the Android app.'); return; }
    setScanning(true); setError('');
    try {
      const mutationAtStart = readSourceMutation(localStorage);
      const result = await PhotoBrowser.chooseFolder();
      const remaining = acknowledgeSourceRescan(localStorage, mutationAtStart, result.photos);
      setSessionClockOverrides({});
      setSelectionMode('folder'); setActivePhotoUris([]);
      setPhotos(result.photos); setOrphanRaws(result.orphanRaws || []); setOccupiedNames(result.occupiedNames || []); setFolder(result.folder); replaceMoves(rescanRequiredRef.current.size || remaining.length ? Object.fromEntries(result.photos.map(photo => [photo.uri, ''])) : {}); setOffset('0'); setConfirmedLocal(false); setConfirmedZone(false);
      setAnchorClock(null);
      setDatePairing(null);
      setActiveFolderUri(result.persisted ? result.folderUri : '');
      if (rescanRequiredRef.current.size || remaining.length) setNotice(`The selected photos start unassigned for review.${!result.persisted ? ' Folder access is temporary; choose it again after restarting.' : ''}`);
      else if (!result.persisted) setNotice('Folder access is temporary; choose it again after restarting.');
      setRescanRequired(new Set(remaining));
    }
    catch (e) { if (!String(e.message).includes('cancelled')) setError(e.message || 'Could not scan folder.'); }
    finally { setScanning(false); }
  }
  async function choosePhotos() {
    if (updatingAccess) return;
    if (!Capacitor.isNativePlatform()) { setError('Photo selection is available in the Android app.'); return; }
    setScanning(true); setError('');
    try {
      const mutationAtStart = readSourceMutation(localStorage);
      const result = await PhotoBrowser.choosePhotos();
      applySelectedPhotos(result, mutationAtStart);
    } catch (e) { if (!String(e.message).includes('cancelled')) setError(e.message || 'Could not read selected photos.'); }
    finally { setScanning(false); }
  }
  function applySelectedPhotos(result, mutationAtStart = null) {
    const remaining = acknowledgeSourceRescan(localStorage, mutationAtStart, result.photos);
    setSessionClockOverrides({});
    setSelectionMode('files'); setPhotos(result.photos); setOrphanRaws([]); setOccupiedNames([]); setFolder('Selected photos'); setActiveFolderUri(''); setActivePhotoUris(result.persisted ? result.photos.map(photo => photo.uri) : []); replaceMoves(rescanRequiredRef.current.size || remaining.length ? Object.fromEntries(result.photos.map(photo => [photo.uri, ''])) : {}); setOffset('0'); setConfirmedLocal(false); setConfirmedZone(false);
    setAnchorClock(null);
    setDatePairing(null);
    setNotice(`${result.photos.length} photo(s) selected${result.skipped ? `; ${result.skipped} file(s) unavailable or unsupported` : ''}. ${result.persisted ? 'Selection can be resumed after restarting.' : 'Access is temporary; select them again after restarting.'}${rescanRequiredRef.current.size || remaining.length ? ' The selected photos start unassigned for review.' : ''} Companion files have not been checked.`);
    setRescanRequired(new Set(remaining));
  }
  function restoreBatchOptions(batch, allowRename, lockedSources, overrides) {
    const savedAnchor = validatedAnchorClock(batch.anchorClock);
    const trustedAnchor = savedAnchor && !lockedSources.has(savedAnchor.photoUri) ? savedAnchor : null;
    const canRestoreOffset = batch.anchorClock == null || trustedAnchor !== null;
    setOffset(canRestoreOffset && typeof batch.offset === 'string' ? batch.offset : '0');
    setSessionClockOverrides(overrides);
    setAnchorClock(trustedAnchor);
    const pairing = batch.datePairing;
    setDatePairing(pairing && typeof pairing === 'object' && !Array.isArray(pairing) ? {
      photoUri: typeof pairing.photoUri === 'string' ? pairing.photoUri : '',
      sessionId: typeof pairing.sessionId === 'string' ? pairing.sessionId : '',
      photoDate: typeof pairing.photoDate === 'string' ? pairing.photoDate : null,
      diveDate: typeof pairing.diveDate === 'string' ? pairing.diveDate : null,
    } : null);
    setGpsMode(['replace', 'keep'].includes(batch.gpsMode) ? batch.gpsMode : 'replace');
    if (allowRename && typeof batch.renameEnabled === 'boolean') toggleRenameEnabled(batch.renameEnabled);
    if (typeof batch.renamePreset === 'string' && (batch.renamePreset === 'custom' || RENAME_PRESETS.some(p => p.id === batch.renamePreset))) changeRenamePreset(batch.renamePreset);
    if (typeof batch.customRenameTemplate === 'string' && batch.customRenameTemplate.trim()) changeCustomRenameTemplate(batch.customRenameTemplate);
    if (typeof batch.mtimeEnabled === 'boolean') toggleMtimeEnabled(batch.mtimeEnabled);
    setMatchingMode(['sequence', 'clock'].includes(batch.matchingMode) ? batch.matchingMode : 'sequence');
    setTimeAlignMode(['dive-start', 'clock-offset'].includes(batch.timeAlignMode) ? batch.timeAlignMode : 'dive-start');
    setBatchGap(typeof batch.batchGap === 'string' ? batch.batchGap : '');
    setConfirmedLocal(false); setConfirmedZone(false);
  }
  async function resumeFolder(batchOverride = null) {
    if (updatingAccess) return;
    const targetBatch = batchOverride?.folderUri ? batchOverride : rememberedBatch;
    if (!targetBatch?.folderUri) return;
    setScanning(true); setError('');
    const clockRevision = clockResetRevision.current;
    try {
      const mutationAtStart = readSourceMutation(localStorage);
      const result = await PhotoBrowser.resumeFolder({ uri: targetBatch.folderUri });
      if (clockRevision !== clockResetRevision.current) { setNotice('Sessions changed during scanning. Rescan the saved folder again.'); return; }
      const remaining = acknowledgeSourceRescan(localStorage, mutationAtStart, result.photos);
      setSelectionMode('folder'); setActivePhotoUris([]);
      const locked = new Set([...rescanRequiredRef.current, ...(targetBatch.needsRescan || []),
        ...sourceMutationUris(mutationAtStart, result.photos), ...remaining]);
      const overrides = restoreSessionClockOverrides(targetBatch.sessionClockOverrides, sessionsRef.current);
      lockChangedSessionClockSources(targetBatch, result.photos, overrides, locked);
      const restored = lockRescannedSources(restoreMoves(targetBatch, result.photos, new Set(sessionsRef.current.map(sessionKey))), result.photos, locked);
      setPhotos(result.photos); setOrphanRaws(result.orphanRaws || []); setOccupiedNames(result.occupiedNames || []); setFolder(result.folder); setActiveFolderUri(result.folderUri); replaceMoves(restored.moves);
      restoreBatchOptions(targetBatch, true, locked, overrides);
      setNotice(restored.dropped ? `${restored.dropped} assignment(s) need review because their sources or sessions changed.` : 'Folder rescanned. Confirm time settings again before matching.');
      setRescanRequired(new Set(remaining));
    } catch (e) { setError(e.message || 'Could not resume folder. Choose it again.'); }
    finally { setScanning(false); }
  }
  async function resumePhotos(batchOverride = null) {
    if (updatingAccess) return;
    const targetBatch = Array.isArray(batchOverride?.photoUris) && batchOverride.photoUris.length ? batchOverride : rememberedBatch;
    if (!Array.isArray(targetBatch?.photoUris) || !targetBatch.photoUris.length) return;
    setScanning(true); setError('');
    const clockRevision = clockResetRevision.current;
    try {
      const mutationAtStart = readSourceMutation(localStorage);
      const result = await PhotoBrowser.resumePhotos({ uris: targetBatch.photoUris });
      if (clockRevision !== clockResetRevision.current) { setNotice('Sessions changed during scanning. Rescan the saved photos again.'); return; }
      if (!result.photos.length) throw new Error('Saved photos are unavailable. Select them again or reconnect their storage.');
      const remaining = acknowledgeSourceRescan(localStorage, mutationAtStart, result.photos);
      const locked = new Set([...rescanRequiredRef.current, ...(targetBatch.needsRescan || []),
        ...sourceMutationUris(mutationAtStart, result.photos), ...remaining]);
      const overrides = restoreSessionClockOverrides(targetBatch.sessionClockOverrides, sessionsRef.current);
      lockChangedSessionClockSources(targetBatch, result.photos, overrides, locked);
      const restored = lockRescannedSources(restoreMoves(targetBatch, result.photos, new Set(sessionsRef.current.map(sessionKey))), result.photos, locked);
      setSelectionMode('files'); setPhotos(result.photos); setOrphanRaws([]); setOccupiedNames([]); setFolder('Selected photos'); setActiveFolderUri(''); setActivePhotoUris(targetBatch.photoUris); replaceMoves(restored.moves);
      restoreBatchOptions(targetBatch, false, locked, overrides);
      setNotice(`Saved photos rescanned.${result.skipped ? ` ${result.skipped} file(s) unavailable or access expired; select them again if needed.` : ''}${restored.dropped ? ` ${restored.dropped} assignment(s) need review because their sources or sessions changed.` : ''} Companion files have not been checked.`);
      setRescanRequired(new Set(remaining));
    } catch (e) { setError(e.message || 'Could not resume the saved photos.'); }
    finally { setScanning(false); }
  }
  async function forgetPhotos() {
    if (updatingAccess || scanning) return;
    if (!Array.isArray(rememberedBatch?.photoUris) || !rememberedBatch.photoUris.length) return;
    setScanning(true);
    try {
      const protectedPhotos = workspaceProtectedPhotoUris(workspacesRef.current);
      const releasable = rememberedBatch.photoUris.filter(uri => !protectedPhotos.has(uri));
      if (releasable.length && Capacitor.isNativePlatform()) await PhotoBrowser.forgetPhotos({ uris: releasable });
      localStorage.removeItem('pme.batch.v1');
      const wasActive = activePhotoUris.length > 0 && activePhotoUris.length === rememberedBatch.photoUris.length && activePhotoUris.every(uri => rememberedBatch.photoUris.includes(uri));
      savedPhotoPermissions.current = []; if (wasActive) setActivePhotoUris([]); setRememberedBatch(null);
      if (wasActive || !photos.length) setRescanRequired(new Set());
      if (wasActive) { setPhotos([]); setOrphanRaws([]); setOccupiedNames([]); setFolder(''); replaceMoves({}); setSessionClockOverrides({}); setConfirmedLocal(false); setConfirmedZone(false); }
      setNotice('Saved photo selection forgotten. The files were not changed.');
    } catch { setError('Could not forget the saved photo selection or its permissions.'); }
    finally { setScanning(false); }
  }
  async function forgetFolder() {
    if (updatingAccess || scanning) return;
    if (!rememberedBatch?.folderUri) return;
    setScanning(true);
    try {
      const protectedFolders = workspaceProtectedFolderUris(workspacesRef.current);
      if (!protectedFolders.has(rememberedBatch.folderUri) && Capacitor.isNativePlatform()) await PhotoBrowser.forgetFolder({ uri: rememberedBatch.folderUri });
      localStorage.removeItem('pme.batch.v1');
      const wasActive = activeFolderUri === rememberedBatch.folderUri;
      if (wasActive) setActiveFolderUri(''); setRememberedBatch(null);
      if (wasActive || !photos.length) setRescanRequired(new Set());
      if (wasActive) { setPhotos([]); setOrphanRaws([]); setOccupiedNames([]); setFolder(''); replaceMoves({}); setSessionClockOverrides({}); setConfirmedLocal(false); setConfirmedZone(false); }
      setNotice('Saved folder forgotten. The files were not changed.');
    } catch { setError('Could not forget the saved folder or its permission.'); }
    finally { setScanning(false); }
  }
  function currentWorkspaceSnapshot() {
    const liveBatch = photos.length > 0 || activeFolderUri || activePhotoUris.length > 0
      ? {
        ...(activeFolderUri ? { folderUri: activeFolderUri } : {}),
        ...(activePhotoUris.length ? { photoUris: activePhotoUris } : {}),
        folder,
        selectionMode,
        sources: photos.map(p => ({ uri: p.uri, size: p.size, modified: p.modified })),
        moves,
        needsRescan: [...rescanRequired],
        offset,
        sessionClockOverrides,
        anchorClock,
        datePairing,
        gpsMode,
        renameEnabled,
        renamePreset,
        customRenameTemplate,
        mtimeEnabled,
        matchingMode,
        timeAlignMode,
        batchGap,
      }
      : rememberedBatch;
    return { sessions: sessionsRef.current, siteZone, zoneSuggestions, batch: liveBatch };
  }
  function saveWorkspaceSet({ asNew = false, targetId = null } = {}) {
    if (scanning || updatingAccess || draftOperationBusy()) return;
    const id = asNew ? null : (targetId || activeWorkspaceId);
    try {
      const { workspaces: next, saved } = upsertWorkspace(workspacesRef.current, currentWorkspaceSnapshot(), {
        id,
        name: asNew || !id ? workspaceName : '',
      });
      writeWorkspaces(localStorage, next);
      workspacesRef.current = next;
      setWorkspaces(next);
      setActiveWorkspaceId(saved.id);
      if (asNew || !id) setWorkspaceName('');
      const moveCount = Object.keys(saved.batch?.moves || {}).length;
      setError('');
      setNotice(`Saved "${saved.name}" (${saved.sessions.length} session(s), ${moveCount} manual assignment(s)).`);
    } catch (e) { setError(e.message || 'Could not save this session set.'); }
  }
  async function loadWorkspaceSet(workspace) {
    if (!workspace || scanning || updatingAccess || draftOperationBusy() || pendingImportRef.current || nativeImport) return;
    if (pendingSourceMutation.current && !pendingSourceMutation.current.settled) {
      setError('Finish or check the active photo operation before switching session sets.'); return;
    }
    setError('');
    clockResetRevision.current++;
    invalidateClockReview();
    const restoredSessions = structuredClone(workspace.sessions || []);
    sessionsRef.current = restoredSessions;
    setSessions(restoredSessions);
    setDuplicateReviews([]); setManual(false); setEditingKey(null);
    const nextZone = workspace.siteZone?.trim() || deviceZone;
    setSiteZone(nextZone);
    try { localStorage.setItem('pme.preferredZone', nextZone); } catch {}
    setZoneSuggestions(structuredClone(workspace.zoneSuggestions || {}));
    setZoneConfirmations({}); setConfirmedLocal(false); setConfirmedZone(false);
    setActiveWorkspaceId(workspace.id);

    const batch = workspace.batch;
    if (!batch) {
      replaceMoves({}); setSessionClockOverrides({}); setOffset('0'); setAnchorClock(null); setDatePairing(null);
      setNotice(`Loaded "${workspace.name}" (${restoredSessions.length} session(s)).`);
      return;
    }
    if (batch.folderUri || batch.photoUris?.length) {
      try {
        const persisted = persistSelectionWithMutationLocks(localStorage, batch);
        setRememberedBatch(persisted);
        savedPhotoPermissions.current = persisted.folderUri ? [] : (persisted.photoUris || []);
        if (Capacitor.isNativePlatform()) {
          if (persisted.folderUri) await resumeFolder(persisted);
          else if (persisted.photoUris?.length) await resumePhotos(persisted);
          return;
        }
      } catch {
        setError('Could not restore the saved photo selection.');
        return;
      }
    }
    if (currentPhotos.current.length > 0) {
      const mutationLocks = sourceMutationUris(readSourceMutation(localStorage), currentPhotos.current);
      const locked = new Set([...rescanRequiredRef.current, ...(batch.needsRescan || []), ...mutationLocks]);
      const applied = applyWorkspaceToLoadedPhotos(workspace, currentPhotos.current, locked);
      replaceMoves(applied.moves);
      restoreBatchOptions(batch, selectionMode === 'folder', locked, applied.overrides);
      setNotice(`Loaded "${workspace.name}".${applied.dropped ? ` ${applied.dropped} assignment(s) need review.` : ' Confirm time settings before reviewing.'}`);
    } else {
      const overrides = restoreSessionClockOverrides(batch.sessionClockOverrides, restoredSessions);
      replaceMoves({});
      restoreBatchOptions(batch, false, new Set(), overrides);
      setNotice(`Loaded "${workspace.name}" (${restoredSessions.length} session(s)). Select photos to match.`);
    }
  }
  async function deleteWorkspaceSet(workspace) {
    if (!workspace || scanning || updatingAccess || draftOperationBusy()) return;
    if (!window.confirm(`Delete saved session set "${workspace.name}"?`)) return;
    try {
      const next = removeWorkspace(workspacesRef.current, workspace.id);
      writeWorkspaces(localStorage, next);
      workspacesRef.current = next;
      setWorkspaces(next);
      if (activeWorkspaceId === workspace.id) setActiveWorkspaceId(null);
      if (Capacitor.isNativePlatform()) {
        const keepFolders = workspaceProtectedFolderUris(next);
        if (rememberedBatch?.folderUri) keepFolders.add(rememberedBatch.folderUri);
        if (activeFolderUri) keepFolders.add(activeFolderUri);
        if (workspace.batch?.folderUri && !keepFolders.has(workspace.batch.folderUri)) {
          await PhotoBrowser.forgetFolder({ uri: workspace.batch.folderUri }).catch(() => {});
        }
        const keepPhotos = workspaceProtectedPhotoUris(next);
        for (const uri of [...(rememberedBatch?.photoUris || []), ...activePhotoUris]) keepPhotos.add(uri);
        const releasable = (workspace.batch?.photoUris || []).filter(uri => !keepPhotos.has(uri));
        if (releasable.length) await PhotoBrowser.forgetPhotos({ uris: releasable }).catch(() => {});
      }
      setNotice(`Deleted saved set "${workspace.name}".`);
    } catch (e) { setError(e.message || 'Could not delete the saved session set.'); }
  }
  async function clearOpenedWorkspace() {
    if (scanning || updatingAccess || draftOperationBusy() || pendingImportRef.current || nativeImport) return;
    if (pendingSourceMutation.current && !pendingSourceMutation.current.settled) {
      setError('Finish or check the active photo operation before clearing.'); return;
    }
    if (!sessions.length && !photos.length && !rememberedBatch) return;
    if (!window.confirm('Clear currently opened sessions and photo grouping from the screen? Saved session sets are kept.')) return;
    setScanning(true);
    try {
      if (Capacitor.isNativePlatform()) {
        const keepFolders = workspaceProtectedFolderUris(workspacesRef.current);
        const folderToRelease = activeFolderUri || rememberedBatch?.folderUri;
        if (folderToRelease && !keepFolders.has(folderToRelease)) {
          await PhotoBrowser.forgetFolder({ uri: folderToRelease }).catch(() => {});
        }
        const keepPhotos = workspaceProtectedPhotoUris(workspacesRef.current);
        const photosToRelease = [...new Set([...activePhotoUris, ...(rememberedBatch?.photoUris || [])])].filter(uri => !keepPhotos.has(uri));
        if (photosToRelease.length) await PhotoBrowser.forgetPhotos({ uris: photosToRelease }).catch(() => {});
      }
      savedPhotoPermissions.current = [];
      if (rescanRequiredRef.current.size === 0) {
        localStorage.removeItem('pme.batch.v1');
        setRememberedBatch(null);
      } else if (rememberedBatch) {
        const lockedOnly = persistSelectionWithMutationLocks(localStorage, { sources: rememberedBatch.sources || [], moves: {}, needsRescan: [...rescanRequiredRef.current] });
        setRememberedBatch(lockedOnly);
      }
      clockResetRevision.current++;
      invalidateClockReview();
      sessionsRef.current = []; setSessions([]);
      setPhotos([]); setOrphanRaws([]); setOccupiedNames([]); setFolder('');
      setActiveFolderUri(''); setActivePhotoUris([]);
      replaceMoves({}); setSessionClockOverrides({}); setOffset('0');
      setAnchorClock(null); setDatePairing(null);
      setZoneSuggestions({}); setZoneConfirmations({});
      setConfirmedLocal(false); setConfirmedZone(false);
      setDuplicateReviews([]); setManual(false); setEditingKey(null);
      setActiveWorkspaceId(null); setError('');
      setNotice('Cleared opened sessions and photo grouping. Saved session sets are kept.');
    } finally { setScanning(false); }
  }
  async function checkHistory() {
    if (historyController.current) return;
    const controller = new AbortController(); historyController.current = controller; setCheckingHistory(true); setNotice('Checking local edit history…');
    let index;
    try {
      index = Capacitor.isNativePlatform() ? nativeHistoryIndex(PhotoBrowser) : await openHistoryIndex();
      const total = await index.count();
      if (controller.signal.aborted) return;
      if (!total) { setNotice('No local edit history is stored. Prior edits remain unknown.'); return; }
      const eligible = photos.filter(photo => photo.provenance === 'not found' && photo.metadataStatus !== 'unreadable');
      for (const [position, photo] of eligible.entries()) {
        if (controller.signal.aborted) break;
        setHistoryProgress({ current: position + 1, total: eligible.length });
        const result = await lookupHistory({ provenance: 'absent', count: async () => total, signal: controller.signal, fingerprint: async signal => {
          const cancel = () => { PhotoBrowser.cancelFingerprint().catch(() => {}); };
          signal.addEventListener('abort', cancel, { once: true });
          try { if (signal.aborted) throw new Error('Cancelled'); const task = PhotoBrowser.fingerprint({ uri: photo.uri }); if (signal.aborted) cancel(); return await task; }
          finally { signal.removeEventListener('abort', cancel); }
        }, find: index.find });
        if (!controller.signal.aborted) setHistory(old => ({ ...old, [photo.uri]: result }));
      }
      if (!controller.signal.aborted) setNotice('Local history check finished. A match requires review; no match does not prove a photo is untouched.');
    } catch { if (!controller.signal.aborted) setError('Local edit history is unavailable.'); }
    finally { index?.close(); if (historyController.current === controller) { historyController.current = null; setCheckingHistory(false); setHistoryProgress(null); if (controller.signal.aborted) setNotice('History check cancelled. Unchecked photos remain uncertain.'); } }
  }
  const sessionLabel = (session, index) => {
    const name = session.site || `Session ${session.number ?? index + 1}`;
    const wall = matchingSessionWallTime(session.start, deviceZone);
    return wall ? `${name} · ${wall.slice(0, 16).replace('T', ' ')}` : name;
  };
  const windows = useMemo(() => sessions.flatMap(s => {
    const wall = matchingSessionWallTime(s.start, deviceZone);
    if (!wall) return [];
    try { const startNs = wallTimeNanoseconds(wall), durationNs = (Number.isFinite(s.durationSeconds) ? s.durationSeconds : 0) * 1_000_000_000; return Number.isSafeInteger(durationNs) && durationNs >= 0 ? [{ id: sessionKey(s), wall, startNs, endNs: startNs + BigInt(durationNs) }] : []; }
    catch { return []; }
  }), [sessions, deviceZone]);
  const sessionLookup = useMemo(() => {
    const result = new Map();
    sessions.forEach((session, index) => { const key = sessionKey(session); if (!result.has(key)) result.set(key, { session, index }); });
    return result;
  }, [sessions]);
  const photoLookup = useMemo(() => {
    const result = new Map();
    photos.forEach(photo => { if (!result.has(photo.uri)) result.set(photo.uri, photo); });
    return result;
  }, [photos]);
  const photoFacts = useMemo(() => new Map(photos.map(photo => {
    const confirmed = baselineForPhoto(photo, baselines[photo.uri]);
    const exif = exifWallTime(photo.captureTime, photo.subseconds);
    const digitized = exifWallTime(photo.digitizedTime, photo.digitizedSubseconds);
    const embedded = embeddedBaselineForPhoto(photo);
    const baseline = confirmed || embedded || exif || digitized || filenameTimeEstimate(photo.name);
    const baselineSource = confirmed ? 'user-confirmed for review' : embedded ? 'embedded original time, review required' : exif ? 'EXIF capture time, history unchecked' : digitized ? 'EXIF digitization time, review required' : baseline ? 'filename timestamp estimate, device timezone' : 'unavailable';
    return [photo, { baseline, baselineSource }];
  })), [photos, baselines, deviceZone]);
  function anchorBaselineForPhoto(photo) {
    if (!photo || photo.metadataStatus === 'unreadable' || rescanRequired.has(photo.uri)) return null;
    return photoFacts.get(photo).baseline;
  }
  const pairedPhoto = photoLookup.get(datePairing?.photoUri);
  const pairedSession = sessionLookup.get(datePairing?.sessionId)?.session;
  const photoDate = pairedPhoto && !rescanRequired.has(pairedPhoto.uri) ? photoFacts.get(pairedPhoto).baseline?.slice(0, 10) : null;
  const diveDate = matchingSessionWallTime(pairedSession?.start, deviceZone)?.slice(0, 10);
  // An explicit pair is trusted only when both saved dates still match the
  // selected records. Missing evidence is incomplete, not an automatic match.
  const pairedPhotoDate = datePairing?.photoDate && datePairing.photoDate === photoDate ? photoDate : null;
  const pairedDiveDate = datePairing?.diveDate && datePairing.diveDate === diveDate ? diveDate : null;
  const alignedDays = useMemo(() => datePairing
    ? dayShiftForDates(pairedPhotoDate, pairedDiveDate)
    : relativeDayShift(photos.map(photo => photoFacts.get(photo).baseline), windows.map(item => item.wall)),
  [datePairing, pairedPhotoDate, pairedDiveDate, photos, photoFacts, windows]);
  const pairingIncomplete = datePairing !== null && alignedDays === null;
  const staleAnchorClock = anchorClock !== null && (anchorClock.dayShift !== alignedDays ||
    anchorBaselineForPhoto(photoLookup.get(anchorClock.photoUri)) !== anchorClock.baseline);
  const clockOffset = staleAnchorClock ? '0' : offset;
  const seconds = Number(clockOffset);
  const usableOffset = clockOffset.trim() !== '' && Number.isSafeInteger(seconds);
  useEffect(() => {
    if (!staleAnchorClock) return;
    setAnchorClock(null);
    setOffset('0');
    setNotice('The date shift or anchor photo changed or became unavailable. The anchor clock estimate was cleared.');
  }, [staleAnchorClock]);
  useEffect(() => { setSnapshot(null); setRechecks({}); setStorageHints(null); }, [photos, sessions, offset, sessionClockOverrides, datePairing, alignedDays, staleAnchorClock, confirmedLocal, siteZone, confirmedZone, zoneSuggestions, zoneConfirmations, moves, gpsMode, renameEnabled, activeRenameTemplate, occupiedNames, history, baselines, zoneResults, mtimeEnabled, matchingMode, timeAlignMode, batchGap]);
  useEffect(() => { zoneGeneration.current++; setZoneResults({}); setZoneChoices({}); setResolvingZones(false); }, [photos, sessions, offset, sessionClockOverrides, datePairing, alignedDays, staleAnchorClock, siteZone, confirmedZone, zoneSuggestions, zoneConfirmations, moves, history, baselines, matchingMode, timeAlignMode, batchGap]);
  const hasClockOverrides = Object.keys(sessionClockOverrides).length > 0;
  const clockOverrideMoves = hasClockOverrides ? moves : null;
  const clockOverrideGrouping = hasClockOverrides ? `${matchingMode}/${batchGap}` : '';
  const zoneBatchRevision = useMemo(() => crypto.randomUUID(), [photos, offset, sessionClockOverrides, clockOverrideMoves, clockOverrideGrouping, datePairing, alignedDays, staleAnchorClock, history, baselines]);
  useEffect(() => { setZoneConfirmations({}); setConfirmedZone(false); }, [zoneBatchRevision]);
  const batchZoneConfirmed = confirmedZone && confirmedZoneRevision === zoneBatchRevision;
  const zoneForSession = session => session ? effectiveSessionZone(session, zoneSuggestions[sessionKey(session)], zoneConfirmations[sessionKey(session)], { zone: siteZone, confirmed: batchZoneConfirmed, revision: zoneBatchRevision }) : { zone: '', confirmed: false, source: 'none' };
  const hasConfirmedPhotoZone = sessions.some(session => zoneForSession(session).confirmed);
  function invalidateClockReview(renewZoneConfirmations = true) {
    zoneGeneration.current++;
    draftGeneration.current++;
    originalGeneration.current++;
    snapshotRef.current = null;
    setSnapshot(null);
    setZoneResults({});
    setZoneChoices({});
    setResolvingZones(false);
    if (renewZoneConfirmations) {
      setZoneConfirmations({});
      setConfirmedZone(false);
    }
    setBatchSelection([]);
    setBatchReview(null);
    setDraftReopened({});
  }
  function updateBatchClock(value) {
    if (scanning || draftOperationBusy()) return;
    invalidateClockReview();
    setOffset(value);
    setAnchorClock(null);
  }
  function updateSessionClock(session, value) {
    if (scanning || draftOperationBusy()) return;
    invalidateClockReview();
    setSessionClockOverrides(old => setSessionClockOverride(old, session, value));
  }
  function updateDatePairing(pairing) {
    invalidateClockReview();
    setConfirmedLocal(false);
    setDatePairing(pairing);
    if (anchorClock) {
      setAnchorClock(null);
      setOffset('0');
      setNotice('Date pairing changed. The anchor clock estimate was cleared.');
    }
  }
  const gapValue = batchGap.trim() === '' ? null : Number(batchGap);
  const gapValid = gapValue === null || Number.isFinite(gapValue) && gapValue >= 1 && gapValue <= 1440;
  const sequence = useMemo(() => !pairingIncomplete && matchingMode === 'sequence' && gapValid && usableOffset
    ? suggestSequenceAssignments(photos.map(photo => ({ id: photo.uri, wall: alignWallTime(photoFacts.get(photo).baseline, alignedDays ?? 0, seconds) })), windows, gapValue)
    : { results: new Map(), thresholds: new Map() }, [photos, photoFacts, alignedDays, pairingIncomplete, seconds, usableOffset, windows, matchingMode, gapValid, gapValue]);
  const sessionStartWalls = useMemo(() => {
    const batchZone = siteZone.trim() || deviceZone;
    return new Map(sessions.map(session => {
      const key = sessionKey(session);
      const sessionZone = typeof zoneSuggestions[key] === 'string' ? zoneSuggestions[key].trim() : '';
      return [key, diveStartWallTime(session, sessionZone || batchZone, deviceZone)];
    }));
  }, [sessions, siteZone, zoneSuggestions, deviceZone]);
  const photoAssignments = useMemo(() => photos.map(photo => {
    const { baseline, baselineSource } = photoFacts.get(photo);
    const groupingTime = !pairingIncomplete && usableOffset ? alignWallTime(baseline, alignedDays ?? 0, seconds) : null;
    const suggestion = groupingTime ? matchingMode === 'sequence' ? sequence.results.get(photo.uri) || { status: 'unassigned' } : suggestRelativeAssignment(groupingTime, windows) : { status: 'unassigned' };
    const requested = Object.prototype.hasOwnProperty.call(moves, photo.uri) ? moves[photo.uri] : (suggestion.status === 'suggested' ? suggestion.sessionId : '');
    const chosen = !pairingIncomplete && sessionLookup.has(requested) ? requested : '';
    return { photo, baseline, baselineSource, groupingTime, suggestion, chosen };
  }), [photos, photoFacts, usableOffset, alignedDays, pairingIncomplete, seconds, matchingMode, sequence, windows, moves, sessionLookup]);
  const diveAlignments = useMemo(() => timeAlignMode === 'dive-start'
    ? computeDiveStartAlignments(photoAssignments.map(item => ({ photoId: item.photo.uri, sessionId: item.chosen, baseline: item.baseline })), sessionStartWalls)
    : new Map(), [timeAlignMode, photoAssignments, sessionStartWalls]);
  const photoViews = useMemo(() => new Map(photoAssignments.map(({ photo, baseline, baselineSource, groupingTime, suggestion, chosen }) => {
    if (chosen && !sessionClockOverrides[chosen] && timeAlignMode === 'dive-start' && diveAlignments.has(chosen)) {
      const corrected = usableOffset ? alignPhotoToDiveStart(baseline, diveAlignments.get(chosen), seconds) : null;
      return [photo, { baseline, groupingTime, corrected, override: null, suggestion, chosen, baselineSource }];
    }
    const { corrected, override } = assignedCaptureTime(baseline, alignedDays ?? 0, usableOffset ? seconds : null, chosen, sessionClockOverrides);
    return [photo, { baseline, groupingTime, corrected, override, suggestion, chosen, baselineSource }];
  })), [photoAssignments, usableOffset, alignedDays, seconds, sessionClockOverrides, timeAlignMode, diveAlignments]);
  const photoView = photo => photoViews.get(photo);
  function saveBaseline(photo) {
    const draft = baselineDrafts[photo.uri] || {};
    try {
      const baseline = confirmBaseline(photo, draft.wallTime || '', draft.acknowledged === true);
      setBaselines(old => ({ ...old, [photo.uri]: baseline }));
      setConfirmedZone(false);
      setBaselineErrors(old => ({ ...old, [photo.uri]: '' }));
    } catch (e) { setBaselineErrors(old => ({ ...old, [photo.uri]: e.message || 'Invalid baseline' })); }
  }
  const anchorPhoto = photoLookup.get(anchorUri);
  const anchorBaseline = anchorBaselineForPhoto(anchorPhoto);
  let anchorEstimate = null;
  if (!pairingIncomplete && anchorBaseline && anchorActual) {
    try {
      const actual = anchorActual.trim().replace(' ', 'T');
      const alignedAnchor = alignWallTime(anchorBaseline, alignedDays ?? 0, 0);
      anchorEstimate = estimateCameraError(alignedAnchor, actual);
    } catch {}
  }
  const grouped = useMemo(() => {
    const result = new Map(sessions.map(session => [sessionKey(session), []]));
    result.set('', []);
    const ordered = [...photos].sort((a, b) => (photoFacts.get(a).baseline || '9999').localeCompare(photoFacts.get(b).baseline || '9999') || a.name.localeCompare(b.name));
    for (const photo of ordered) {
      const view = photoViews.get(photo);
      result.get(view.chosen).push({ photo, view });
    }
    return result;
  }, [sessions, photos, photoFacts, photoViews]);
  const groups = [...sessions.map((session, index) => ({ key: sessionKey(session), label: sessionLabel(session, index) })), { key: '', label: 'Unassigned' }];
  const selectedPhoto = photoLookup.get(selectedPhotoUri);
  const selectedView = selectedPhoto ? photoView(selectedPhoto) : null;
  const assignmentPaused = scanning || updatingAccess || draftWorking || Boolean(pendingSourceMutation.current && !pendingSourceMutation.current.settled);
  const assignmentRevision = useMemo(() => Symbol(), [photos, sessions, rescanRequired, history, baselines]);
  useEffect(() => {
    setAssignments(current => current.revision === null || current.revision === assignmentRevision ? current : assignmentState(current.moves));
  }, [assignmentRevision]);
  function canChangeAssignment(photo) {
    return photoLookup.get(photo.uri) === photo && !pairingIncomplete && !assignmentPaused &&
      !draftOperationBusy() && !ownSourceMutation.current && !(pendingSourceMutation.current && !pendingSourceMutation.current.settled) &&
      !rescanRequiredRef.current.has(photo.uri);
  }
  function reassignPhoto(photo, target, origin) {
    if (!canChangeAssignment(photo) || target === origin || photoView(photo).chosen !== origin ||
      (target !== '' && !sessionLookup.has(target))) return false;
    changeAssignment(photo, target);
    return true;
  }
  function dropPhoto(photo, target, origin) {
    if (!reassignPhoto(photo, target, origin)) return;
    const entry = sessionLookup.get(target);
    setNotice(`Moved ${photo.name} to ${entry ? sessionLabel(entry.session, entry.index) : 'Unassigned'}.`);
  }
  function resetAssignment(photo) {
    if (!canChangeAssignment(photo) || !Object.prototype.hasOwnProperty.call(moves, photo.uri)) return;
    changeAssignment(photo, undefined);
  }
  function assignAllUnassigned(targetSessionKey) {
    if (!targetSessionKey || !sessionLookup.has(targetSessionKey) || pairingIncomplete || assignmentPaused) return;
    const unassignedItems = grouped.get('') || [];
    const movable = unassignedItems.map(item => item.photo).filter(photo => canChangeAssignment(photo));
    if (!movable.length) return;
    invalidateClockReview(hasClockOverrides);
    setAssignments(current => {
      const nextMoves = { ...current.moves };
      for (const photo of movable) nextMoves[photo.uri] = targetSessionKey;
      return assignmentState(nextMoves);
    });
    const entry = sessionLookup.get(targetSessionKey);
    setNotice(`Assigned ${movable.length} unassigned photo(s) to ${entry ? sessionLabel(entry.session, entry.index) : 'session'}.`);
  }
  function changeAssignment(photo, target) {
    invalidateClockReview(hasClockOverrides);
    setAssignments(current => recordAssignment(current, assignmentRevision, photo.uri, target));
  }
  function availableAssignmentChange(direction) {
    const entry = nextAssignmentChange(assignments, assignmentRevision, direction);
    const photo = entry && photoLookup.get(entry.uri);
    if (!photo || !canChangeAssignment(photo)) return null;
    if ([entry.before, entry.after].some(target => target && !sessionLookup.has(target))) return null;
    return { entry, photo };
  }
  function replayAssignmentChange(direction) {
    const available = availableAssignmentChange(direction);
    if (!available) return;
    const { entry, photo } = available;
    invalidateClockReview(hasClockOverrides);
    setAssignments(current => replayAssignment(current, assignmentRevision, direction, entry));
    setNotice(`Assignment ${direction === 'undo' ? 'undone' : 'redone'} for ${photo.name}.`);
  }
  const noActivePhotos = !photos.length && !activeFolderUri && !activePhotoUris.length;
  const canRescanFolder = Boolean(rememberedBatch?.folderUri && (activeFolderUri === rememberedBatch.folderUri || noActivePhotos));
  const rememberedPhotoUris = useMemo(() => new Set(Array.isArray(rememberedBatch?.photoUris) ? rememberedBatch.photoUris : []), [rememberedBatch?.photoUris]);
  const canRescanPhotos = Boolean(Array.isArray(rememberedBatch?.photoUris) && rememberedBatch.photoUris.length && (noActivePhotos || activePhotoUris.length === rememberedBatch.photoUris.length && activePhotoUris.every(uri => rememberedPhotoUris.has(uri))));
  const filteredReviewFiles = useMemo(() => snapshot ? filterReviewFiles(snapshot.files, reviewFilter) : [], [snapshot, reviewFilter]);
  const draftOutcomeFiles = useMemo(() => snapshot ? snapshot.files.filter(file => draftOutcomes[file.source.uri]) : [], [snapshot, draftOutcomes]);
  const currentReviewPage = Math.min(reviewPage, Math.max(0, Math.ceil(filteredReviewFiles.length / REVIEW_PAGE_SIZE) - 1));
  const visibleReviewFiles = filteredReviewFiles.slice(currentReviewPage * REVIEW_PAGE_SIZE, (currentReviewPage + 1) * REVIEW_PAGE_SIZE);
  useEffect(() => { setReviewPage(0); }, [snapshot, reviewFilter]);
  function isValidIanaZone(zone) {
    if (typeof zone !== 'string' || !/^[A-Za-z]/.test(zone.trim())) return false;
    try { new Intl.DateTimeFormat('en', { timeZone: zone.trim() }); return true; }
    catch { return false; }
  }
  function buildSnapshot(overrides = {}) {
    const nextAllowMissingExif = overrides.allowMissingExif ?? allowMissingExif;
    const nextZoneChoices = overrides.zoneChoices ?? zoneChoices;
    const batchZoneOverride = overrides.siteZone !== undefined ? overrides.siteZone : siteZone;
    const fallbackBatchZone = (batchZoneOverride || '').trim() || deviceZone;
    const items = photos.map(photo => {
      const view = photoView(photo);
      const entry = view.chosen === '' ? null : sessionLookup.get(view.chosen);
      const session = entry?.session || null;
      const rawZone = zoneForSession(session);
      const sessionZoneText = session && typeof zoneSuggestions[sessionKey(session)] === 'string' ? zoneSuggestions[sessionKey(session)].trim() : '';
      const resolvedZoneName = sessionZoneText || fallbackBatchZone;
      const resolvedZoneConfirmed = session ? (rawZone.confirmed || isValidIanaZone(resolvedZoneName)) : false;
      const sessionFallback = session && nextAllowMissingExif && !photo.captureTime ? diveStartWallTime(session, resolvedZoneName, deviceZone) : null;
      const effectiveCorrected = view.corrected || sessionFallback;
      const clockOverride = sessionClockOverrides[view.chosen] ? { seconds: view.override, batchSeconds: usableOffset ? seconds : null } : null;
      const nativeResult = zoneResults[photo.uri];
      const matchingNative = nativeResult?.zone === resolvedZoneName && nativeResult.wallTime === effectiveCorrected ? nativeResult : null;
      const zoneResolution = matchingNative || (session && resolvedZoneConfirmed && effectiveCorrected ? resolveWallTimeForPreview(effectiveCorrected, resolvedZoneName) : null);
      return {
        photo,
        session,
        corrected: effectiveCorrected,
        clockOverride,
        baseline: baselineForPhoto(photo, baselines[photo.uri]),
        assignment: session ? sessionLabel(session, entry.index) : null,
        zoneResolution,
        siteZone: resolvedZoneName,
        zoneConfirmed: resolvedZoneConfirmed,
        chosenInstant: nextZoneChoices[photo.uri],
      };
    });
    const estimates = renameEnabled ? estimateRenames(items, occupiedNames, { template: activeRenameTemplate }) : {};
    return createReviewSnapshot(items.map(item => ({ ...item, renameEstimate: estimates[item.photo.uri] })), gpsMode, {
      zoneConfirmed: batchZoneConfirmed || isValidIanaZone(fallbackBatchZone),
      mtimeEnabled,
      renameEnabled,
      allowMissingExif: nextAllowMissingExif,
    });
  }
  function review(overrides = {}) {
    if (pairingIncomplete) { setError('Choose a photo and dive with available dates before reviewing changes.'); return null; }
    if (pendingSourceMutation.current && !pendingSourceMutation.current.settled) { setError('An edit or restore may still be finishing. Check saved batches and write records before reviewing again.'); return null; }
    if (rescanRequired.size) { setError('Some photos require a fresh scan before another review.'); return null; }
    setRechecks({}); setStorageHints(null);
    const built = buildSnapshot(overrides);
    setSnapshot(built);
    return built;
  }
  function choosePhotoZoneOccurrence(uri, epochMillis) {
    const next = { ...zoneChoices, [uri]: epochMillis };
    setZoneChoices(next);
    if (snapshotRef.current) review({ zoneChoices: next });
  }
  function useEarlierOffsetForAllAmbiguous() {
    if (!snapshot) return;
    const next = { ...zoneChoices };
    for (const file of snapshot.files) {
      if (file.zoneStatus === 'ambiguous' && file.zoneCandidates?.length > 0) {
        next[file.source.uri] = String(file.zoneCandidates[0].epochMillis);
      }
    }
    setZoneChoices(next);
    review({ zoneChoices: next });
  }
  function applyDeviceTimezoneNow() {
    if (!deviceZone) return;
    changeSiteZone(deviceZone);
    setConfirmedZone(true);
    setConfirmedZoneRevision(zoneBatchRevision);
    if (snapshotRef.current) review({ siteZone: deviceZone });
  }
  async function checkStorage() {
    const requested = snapshot;
    if (!requested) return;
    if (!Capacitor.isNativePlatform()) { setError('Storage estimates are available in the Android app.'); return; }
    try {
      const hints = await PhotoBrowser.storageHints();
      if (snapshotRef.current === requested) setStorageHints(hints);
    } catch { if (snapshotRef.current === requested) setError('Could not check storage availability.'); }
  }
  function requireRescan(uris, notice) {
    if (!uris.size) return;
    setAssignments(current => current.revision === null ? current : assignmentState(current.moves));
    setRescanRequired(old => new Set([...old, ...uris]));
    setBaselines(old => Object.keys(old).some(uri => uris.has(uri)) ? Object.fromEntries(Object.entries(old).filter(([uri]) => !uris.has(uri))) : old);
    setConfirmedZone(false);
    if (notice) setNotice(notice);
  }
  function invalidateOwnSourcePreview(marker) {
    const present = new Set(currentPhotos.current.map(photo => photo.uri));
    const affected = new Set(sourceMutationUris(marker, currentPhotos.current).filter(uri => present.has(uri)));
    if (!affected.size) return;
    requireRescan(affected, 'An edit or restore was attempted. Rescan affected photos before creating another preview. Saved results and write records remain available.');
    snapshotRef.current = null; setSnapshot(null);
    originalGeneration.current++; setOriginalChecks({}); setOriginalComparisons({}); setRechecks({});
    historyController.current?.abort(); setHistory({});
    setBaselines({}); setBaselineDrafts({}); setBaselineErrors({});
    setConfirmedZone(false); setConfirmedZoneRevision(null); setZoneConfirmations({});
    zoneGeneration.current++; setZoneResults({}); setZoneChoices({}); setResolvingZones(false);
  }
  async function mutateReviewedSources(kind, items, mutate) {
    ownSourceMutation.current = true;
    let mutationId;
    try {
      checkSourceMutationCanStart(localStorage);
      try {
        ({ mutationId } = await PhotoBrowser.reserveSourceMutation());
        if (typeof mutationId !== 'string' || !mutationId) throw new Error('Could not reserve an edit or restore.');
      } catch (failure) {
        const error = new Error(failure?.message || 'Could not start an edit or restore.');
        error.sourceMutationNotStarted = true;
        throw error;
      }
      const current = currentPhotos.current, saved = rememberedBatch?.sources || [];
      const marker = createSourceMutation(kind, items, draftItems, current, mutationId, saved);
      return await withSourceMutation(localStorage, marker, value => {
        pendingSourceMutation.current = value;
        invalidateOwnSourcePreview(value);
        kickBatchSyncRef.current?.();
      }, () => mutate(mutationId), [...current, ...saved]);
    } catch (failure) {
      // This releases an unclaimed reservation after a failed preflight.
      // A claimed request remains visible as active until its worker exits.
      if (mutationId) PhotoBrowser.batchWriteStatus({ abandonMutationId: mutationId }).catch(() => {});
      throw failure;
    } finally {
      // If persisting a lock or settling the marker failed, retain pending
      // evidence and block another preview while saved recovery stays usable.
      try { pendingSourceMutation.current = readSourceMutation(localStorage); }
      catch { pendingSourceMutation.current = { invalid: true, fallback: true, uris: [] }; }
    }
  }
  async function checkOriginals(mode = 'initial') {
    const requested = snapshot;
    if (!requested || originalInFlight.current || rescanRequired.size) return;
    if (!Capacitor.isNativePlatform()) { setError('Original photo access checks are available in the Android app.'); return; }
    const prior = mode === 'compare' ? originalChecks : null;
    const sources = mode === 'compare' ? requested.files.filter(file => prior[file.source.uri]?.state === 'original bytes fingerprinted' && /^[a-f0-9]{64}$/.test(prior[file.source.uri]?.sha256 || '')).map(file => file.source) : requested.files.map(file => file.source);
    if (!sources.length) return;
    originalInFlight.current = true; originalMode.current = mode;
    originalCancel.current = false; setCheckingOriginal(true); setCancellingOriginal(false); setOriginalProgress(null); setOriginalComparisons({}); if (mode === 'initial') setOriginalChecks({}); setError('');
    try {
      if (mode === 'initial') await PhotoBrowser.requestOriginalAccess();
      if (snapshotRef.current !== requested || originalCancel.current) return;
      const generation = originalGeneration.current;
      originalRunning.current = true;
      const result = await PhotoBrowser.checkOriginalAccess({ sources });
      if (snapshotRef.current !== requested || generation !== originalGeneration.current || originalCancel.current) return;
      if (mode === 'compare') {
        const comparisons = compareOriginalFingerprints(prior, result.results);
        setOriginalComparisons(comparisons);
        const changed = new Set(Object.keys(comparisons).filter(uri => comparisons[uri] !== 'matched'));
        requireRescan(changed, 'Some photos changed or could not be compared. Rescan and review those photos before relying on the preview.');
      } else {
        const checks = normalizeOriginalAccess(sources, result?.results);
        setOriginalChecks(checks);
        const changed = new Set(Object.keys(checks).filter(uri => ['source changed', 'source unknown'].includes(checks[uri].state)));
        requireRescan(changed, 'Some sources changed or their details could not be checked. Rescan and review those photos before relying on the preview.');
      }
    } catch (e) {
      if (snapshotRef.current === requested && !originalCancel.current && !String(e.message).includes('cancelled')) {
        if (mode === 'compare') {
          const comparisons = compareOriginalFingerprints(prior, []);
          setOriginalComparisons(comparisons);
          requireRescan(new Set(Object.keys(comparisons)), 'Some photos could not be compared. Rescan and review them before relying on the preview.');
        }
        setError(e.message || 'Could not check original photo access.');
      }
    }
    finally { originalInFlight.current = false; originalMode.current = null; originalRunning.current = false; setCheckingOriginal(false); setCancellingOriginal(false); setOriginalProgress(null); }
  }
  function cancelOriginals() {
    originalCancel.current = true; originalGeneration.current++; setOriginalComparisons({}); if (originalMode.current !== 'compare') setOriginalChecks({}); setCancellingOriginal(true);
    if (originalMode.current === 'compare') setNotice('Fingerprint recheck cancelled. Earlier fingerprints do not confirm the current files.');
    PhotoBrowser.cancelOriginalAccess().catch(() => {});
  }
  async function loadDrafts() {
    const result = await PhotoBrowser.listDraftReviews().catch(() => null);
    setDraftInventory(previous => draftInventorySnapshot(result, previous.items));
    if (!Array.isArray(result?.items)) throw new Error('Could not refresh private drafts.');
    setBatchSelection([]); setBatchReview(null);
  }
  async function refreshSavedDrafts() {
    if (batchWritingRef.current || !Capacitor.isNativePlatform()) return;
    await runDraftOperation(draftRunning, setDraftWorking, async () => {
      try { await loadDrafts(); }
      catch { setDraftMessage('Could not refresh private drafts.'); }
    });
  }
  async function loadBatchHistory() {
    if (draftOperationBusy() || !Capacitor.isNativePlatform()) return;
    draftRunning.current = true; setDraftWorking(true); setDraftMessage('');
    try {
      const result = await PhotoBrowser.listBatchHistory();
      setBatchHistory(result.batches || []);
    } catch (e) { setBatchHistory(null); setDraftMessage(e.message || 'Could not check saved batches.'); }
    finally { draftRunning.current = false; setDraftWorking(false); }
  }
  async function exportSavedBatch(batch) {
    if (!batch?.available || draftOperationBusy() || !Capacitor.isNativePlatform()) return;
    draftRunning.current = true; setDraftWorking(true); setDraftMessage('');
    try {
      const result = await PhotoBrowser.exportBatchReport({ batchId: batch.batchId });
      setDraftMessage(result.cancelled ? 'Report saving cancelled.' : result.verified ? 'Batch report saved and checked.' : 'Batch report was written, but the selected provider did not confirm its contents.');
    } catch (e) { setDraftMessage(e.message || 'Could not save the batch report.'); }
    finally { draftRunning.current = false; setDraftWorking(false); }
  }
  async function reviewPreparedBatch() {
    if (draftOperationBusy() || batchSelection.length === 0 || batchSelection.length > 256 || !Capacitor.isNativePlatform()) return;
    if (batchSelection.some(id => !draftReopened[id]?.result || !draftItems.some(item => item.reviewId === id && !item.journalEvidence))) {
      setBatchReview(null); setDraftMessage('Check each selected draft again before reviewing the batch.'); return;
    }
    const generation = draftGeneration.current;
    draftRunning.current = true; setDraftWorking(true); setDraftMessage(''); setBatchReview(null);
    try {
      const reviewed = await PhotoBrowser.prepareBatchReview({ reviewIds: batchSelection });
      if (generation !== draftGeneration.current) return;
      setBatchReview(reviewed);
      setDraftMessage('Batch reviewed. Check the prepared changes below.');
    } catch (e) { if (generation === draftGeneration.current) setDraftMessage(e.message || 'Could not review the selected drafts.'); }
    finally { draftRunning.current = false; setDraftWorking(false); }
  }
  async function reopenBatchReview(batch) {
    if (!writeAvailable || !canReviewSavedBatch(batch) || draftOperationBusy() || !Capacitor.isNativePlatform()) return;
    const generation = draftGeneration.current;
    draftRunning.current = true; setDraftWorking(true); setDraftMessage(''); setBatchReview(null); setBatchSelection([]);
    try {
      const reviewed = await PhotoBrowser.reopenBatchReview({ batchId: batch.batchId });
      if (generation !== draftGeneration.current) return;
      setBatchReview(reviewed);
      setDraftMessage('Saved batch rechecked. Review its remaining changes below.');
    } catch (e) { if (generation === draftGeneration.current) setDraftMessage(e.message || 'Could not reopen the saved batch.'); }
    finally { draftRunning.current = false; setDraftWorking(false); }
  }
  function exifToIsoWallTime(value) {
    const match = /^(\d{4}):(\d\d):(\d\d) (\d\d):(\d\d):(\d\d)$/.exec(String(value || '').trim());
    return match ? `${match[1]}-${match[2]}-${match[3]}T${match[4]}:${match[5]}:${match[6]}` : null;
  }
  function computeBatchRenamePlan(reviewedItems) {
    if (!renameEnabled || selectionMode !== 'folder' || !activeFolderUri || !renameTemplateCheck.valid || !Array.isArray(reviewedItems) || !reviewedItems.length) {
      return { byReviewId: {}, planned: [], jpegCount: 0, orfCount: 0 };
    }
    const draftUriById = new Map(draftItems.map(item => [item.reviewId, item.uri]));
    const inputs = reviewedItems.map(item => {
      const uri = item.uri || draftUriById.get(item.reviewId) || '';
      const photo = photoLookup.get(uri) || photos.find(p => p.name === item.name) || null;
      const view = photo ? photoView(photo) : null;
      const session = view && view.chosen !== '' ? sessionLookup.get(view.chosen)?.session : null;
      const iso = exifToIsoWallTime(item.corrected);
      const companionState = !photo ? 'none' : photo.companion === 'none found' ? 'none' : photo.companion === 'ORF candidate' ? 'verified' : 'ambiguous';
      return {
        id: item.reviewId,
        uri: photo?.uri || uri,
        name: photo?.name || item.name,
        correctedTime: iso,
        site: session?.site || '',
        baselineVerified: Boolean(iso),
        companionState,
        companionName: companionState === 'verified' ? (photo?.companionName || null) : null,
        companionUri: companionState === 'verified' ? (photo?.companionUri || null) : null,
        pairRecoveryCapable: true,
      };
    });
    const plans = planRenames(inputs, occupiedNames, { template: activeRenameTemplate });
    const byReviewId = {};
    const planned = [];
    let jpegCount = 0, orfCount = 0;
    for (let i = 0; i < plans.length; i++) {
      const plan = plans[i], input = inputs[i];
      const entry = { ...plan, ...input };
      byReviewId[input.id] = entry;
      if (plan.status === 'planned' && input.uri) {
        jpegCount++;
        if (plan.raw) orfCount++;
        planned.push(entry);
      }
    }
    return { byReviewId, planned, jpegCount, orfCount };
  }
  async function loadRenameHistory() {
    if (draftOperationBusy() || !Capacitor.isNativePlatform()) return;
    draftRunning.current = true; setDraftWorking(true); setDraftMessage('');
    try {
      const result = await PhotoBrowser.listRenameHistory();
      setRenameHistory(result.records || []);
    } catch (e) { setRenameHistory(null); setDraftMessage(e.message || 'Could not load rename history.'); }
    finally { draftRunning.current = false; setDraftWorking(false); }
  }
  async function revertRenames(renameId) {
    if (!writeAvailable || !renameId || draftOperationBusy() || !Capacitor.isNativePlatform()) return;
    if (!window.confirm('Revert renamed JPEG and ORF files back to their original names in this folder?\n\nFiles that were moved externally or whose original names are now occupied will be skipped safely.')) return;
    draftRunning.current = true; setDraftWorking(true); setDraftMessage('');
    try {
      const updated = await PhotoBrowser.revertRenameBatch({ renameId, confirmed: true });
      setRenameResult(prev => prev?.renameId === renameId ? updated : prev);
      setRenameHistory(prev => Array.isArray(prev) ? prev.map(r => r.renameId === renameId ? updated : r) : prev);
      const revertedItems = (updated.items || []).filter(item => item.reverted);
      setDraftMessage(updated.status === 'REVERTED'
        ? `Reverted ${revertedItems.length} renamed photo(s) back to their original names. Rescan the folder to refresh the list.`
        : `Reverted ${revertedItems.length} photo(s); some files could not be reverted (check details below).`);
      if (revertedItems.length > 0 && photos.length > 0) {
        requireRescan(new Set(photos.map(p => p.uri)), 'Filenames were reverted. Rescan the folder to refresh photo names.');
      }
    } catch (e) {
      setDraftMessage(e.message || 'Could not revert filenames.');
    } finally { draftRunning.current = false; setDraftWorking(false); }
  }
  async function applyReviewedBatch() {
    const reviewed = batchReview;
    if (!writeAvailable || !reviewed || draftOperationBusy() || !Capacitor.isNativePlatform()) return;
    const renamePlan = computeBatchRenamePlan(reviewed.items);
    const renameSummary = renamePlan.jpegCount > 0 ? { jpegCount: renamePlan.jpegCount, orfCount: renamePlan.orfCount } : null;
    const message = formatApplyConfirmation(reviewed.items, { autoCleanupBackup, renameSummary, mtimeEnabled });
    if (!window.confirm(message)) return;
    ownBatchAwait.current = true; draftRunning.current = true; batchWritingRef.current = true;
    setDraftWorking(true); setBatchWriting(true); setBatchStopping(false); setBatchProgress(0); setBatchTotal(reviewed.items.length); setBatchResult(null); setRenameResult(null); setBatchHistory(null); setDraftMessage('');
    let renameTargets = [];
    try {
      const result = await mutateReviewedSources('batch', reviewed.items,
        mutationId => PhotoBrowser.applyBatchReview({ batchId: reviewed.batchId, reviewToken: reviewed.reviewToken, confirmed: true, mutationId, removeBackupAfterApply: autoCleanupBackup, updateFileMtime: mtimeEnabled }));
      const checked = validateBatchResult(result, reviewed.items);
      setBatchResult({
        reviewed: reviewed.items, items: checked?.items || [], uncertain: !checked, preflightStop: checked?.preflightStop,
      });
      if (checked && renamePlan.planned.length > 0) {
        const okStatuses = new Set(['COMMITTED', 'ALREADY_COMMITTED', 'NO_CHANGE']);
        const okIds = new Set((checked.items || []).filter(item => okStatuses.has(item.status)).map(item => item.reviewId));
        renameTargets = renamePlan.planned.filter(entry => okIds.has(entry.id)).map(entry => ({
          reviewId: entry.id,
          jpegUri: entry.uri,
          originalJpegName: entry.name,
          targetJpegName: entry.jpeg,
          companionUri: entry.companionUri,
          originalOrfName: entry.companionName,
          targetOrfName: entry.raw,
        }));
      }
      const messages = {
        PREFLIGHT_STOP: 'Review the affected photo below.',
        NEEDS_RECOVERY: 'The batch stopped. Check the affected photo’s write record and restore if needed.',
        NEEDS_REVIEW: 'The batch stopped. Review the affected photo before trying again.',
        CANCELLED: 'The batch was stopped. Review the results below.',
        FINISHED: 'Batch operation finished. Review the results below.',
      };
      setDraftMessage(messages[checked?.kind] || 'The batch could not finish. Check write records before trying again.');
    } catch (e) {
      setBatchResult(e.sourceMutationNotStarted ? null : { reviewed: reviewed.items, items: [], uncertain: true });
      setDraftMessage(e.message || 'The batch could not finish. Check write records before trying again.');
    } finally {
      ownBatchAwait.current = false; batchWritingRef.current = false;
      try { await loadDrafts(); } catch { setDraftMessage('Could not refresh saved drafts. Check write records before trying again.'); }
      if (renameTargets.length > 0 && activeFolderUri) {
        try {
          setDraftMessage(`Renaming ${renameTargets.length} photo(s)…`);
          const renamed = await PhotoBrowser.applyFolderRenames({ folderUri: activeFolderUri, confirmed: true, items: renameTargets });
          setRenameResult(renamed);
          const okCount = (renamed.items || []).filter(item => item.status === 'RENAMED').length;
          const warnCount = (renamed.items || []).filter(item => !['RENAMED', 'UNCHANGED'].includes(item.status)).length;
          setDraftMessage(`Edits finished. Renamed ${okCount} photo(s)${warnCount ? `; ${warnCount} skipped or need review` : ''}. Rescan the folder to see updated names.`);
          if (okCount > 0 || warnCount > 0) {
            requireRescan(new Set(renameTargets.map(t => t.jpegUri)), 'Photos were renamed. Rescan the folder to refresh filenames.');
          }
        } catch (renameErr) {
          requireRescan(new Set(renameTargets.map(t => t.jpegUri)), 'Rename results may have changed filenames. Inspect rename history and rescan the folder.');
          setDraftMessage(`Edits finished, but renaming did not finish: ${renameErr.message || 'check folder access'}. Check rename history and inspect the folder before retrying.`);
        }
      }
      draftRunning.current = false; setDraftWorking(false); setBatchWriting(false); setBatchStopping(false);
      ownSourceMutation.current = false;
    }
  }
  function stopBatchWrite() {
    if (!batchWritingRef.current || batchStopping) return;
    setBatchStopping(true);
    PhotoBrowser.stopBatchWrite().catch(() => { setBatchStopping(false); setDraftMessage('Could not request stop. Return to the app and try again.'); });
  }
  async function prepareDrafts() {
    const requested = snapshot;
    if (!requested || pairingIncomplete || staleAnchorClock || pendingSourceMutation.current && !pendingSourceMutation.current.settled || draftOperationBusy() || !Capacitor.isNativePlatform() || rescanRequired.size) return;
    const files = requested.files.filter(file => file.status !== 'unassigned');
    if (!files.length) { setDraftMessage('Assign at least one photo first.'); return; }
    const generation = draftGeneration.current;
    draftCancel.current = false; draftRunning.current = true;
    setDraftWorking(true); setDraftOutcomes({}); setDraftMessage('');
    try {
      for (const [index, file] of files.entries()) {
        if (draftCancel.current || generation !== draftGeneration.current || snapshotRef.current !== requested) break;
        setDraftProgress({ current: index + 1, total: files.length });
        try {
          const request = draftRequest(file, originalChecks[file.source.uri], history[file.source.uri], { allowMissingExif });
          const result = await PhotoBrowser.prepareDraftReview(request);
          if (draftCancel.current || generation !== draftGeneration.current || snapshotRef.current !== requested) break;
          setDraftOutcomes(old => ({ ...old, [file.source.uri]: { result } }));
        } catch (e) {
          if (draftCancel.current || generation !== draftGeneration.current || snapshotRef.current !== requested) break;
          setDraftOutcomes(old => ({ ...old, [file.source.uri]: { error: e.message || 'Photo needs review' } }));
        }
      }
      if (draftCancel.current) setDraftMessage('Draft preparation stopped. Completed or partial copies are listed below.');
      else if (generation === draftGeneration.current) setDraftMessage('Draft preparation finished. Review each photo below.');
    } finally {
      try { await loadDrafts(); } catch { setDraftMessage('Could not refresh private drafts.'); }
      draftRunning.current = false; setDraftWorking(false); setDraftProgress(null);
    }
  }
  function cancelDrafts() {
    draftCancel.current = true;
    PhotoBrowser.cancelDraftReview().catch(() => {});
  }
  function stopQuickPrepare() {
    draftCancel.current = true;
    originalCancel.current = true;
    if (originalRunning.current) setCancellingOriginal(true);
    PhotoBrowser.cancelOriginalAccess().catch(() => {});
    PhotoBrowser.cancelDraftReview().catch(() => {});
  }
  async function prepareAndReviewAll() {
    if (!Capacitor.isNativePlatform()) { review(); return; }
    if (pairingIncomplete) { setError('Choose a photo and dive with available dates before reviewing changes.'); return; }
    if (staleAnchorClock) { setError('Anchor clock estimate is out of date. Check clock settings and try again.'); return; }
    if (pendingSourceMutation.current && !pendingSourceMutation.current.settled) { setError('An edit or restore may still be finishing. Check saved batches and write records before reviewing again.'); return; }
    if (rescanRequired.size) { setError('Some photos require a fresh scan before another review.'); return; }
    if (draftOperationBusy() || originalInFlight.current || scanning || updatingAccess) return;
    setError(''); setRechecks({}); setStorageHints(null);
    const built = buildSnapshot();
    const assigned = built.files.filter(file => file.status !== 'unassigned');
    if (!assigned.length) { setError('Assign at least one photo first.'); return; }
    if (assigned.length > 256) {
      setSnapshot(built);
      setError('More than 256 photos are assigned. Expand Manual controls below to prepare and review up to 256 at a time.');
      return;
    }
    const tzIssues = assigned.filter(file => file.offsetAction === 'unresolved');
    if (tzIssues.length > 0) {
      setSnapshot(built);
      setDraftMessage(`Resolve ${tzIssues.length} timezone issue(s) below, then tap Prepare & Review again.`);
      return;
    }
    const missingExifIssues = !allowMissingExif ? assigned.filter(file => file.missingExifCaptureTime) : [];
    if (missingExifIssues.length > 0) {
      setSnapshot(built);
      setDraftMessage(`${missingExifIssues.length} photo(s) are missing EXIF capture time. Tick "Allow missing EXIF data" below to continue.`);
      return;
    }

    skipSnapshotCancelFor.current = built;
    snapshotRef.current = built;
    setSnapshot(built);
    setOriginalChecks({}); setOriginalComparisons({});
    setDraftOutcomes({}); setBatchSelection([]); setBatchReview(null); setBatchResult(null); setDraftMessage('');

    const generation = ++draftGeneration.current;
    const origGen = ++originalGeneration.current;
    draftCancel.current = false; originalCancel.current = false;
    draftRunning.current = true; originalInFlight.current = true; originalMode.current = 'initial';
    setDraftWorking(true); setCheckingOriginal(true); setCancellingOriginal(false); setOriginalProgress(null);
    setQuickStep({ phase: 'access', current: 0, total: assigned.length });
    const preparedResults = [];
    let failedCount = 0;
    try {
      await PhotoBrowser.requestOriginalAccess();
      if (draftCancel.current || originalCancel.current || generation !== draftGeneration.current) return;
      originalRunning.current = true;
      const sources = assigned.map(file => file.source);
      const accessRaw = await PhotoBrowser.checkOriginalAccess({ sources });
      originalRunning.current = false; originalInFlight.current = false;
      setCheckingOriginal(false); setCancellingOriginal(false); setOriginalProgress(null);
      if (draftCancel.current || originalCancel.current || generation !== draftGeneration.current || origGen !== originalGeneration.current) return;
      const checks = normalizeOriginalAccess(sources, accessRaw?.results);
      setOriginalChecks(checks);
      const changed = new Set(Object.keys(checks).filter(uri => ['source changed', 'source unknown'].includes(checks[uri].state)));
      if (changed.size) {
        requireRescan(changed, 'Some sources changed or could not be checked. Rescan before continuing.');
        return;
      }
      const unreadable = assigned.filter(file => checks[file.source.uri]?.state !== 'original bytes fingerprinted');
      if (unreadable.length === assigned.length) {
        setDraftMessage('Original photo access could not be verified. Grant photo & location access and try again.');
        return;
      }

      for (const [index, file] of assigned.entries()) {
        if (draftCancel.current || generation !== draftGeneration.current) break;
        setQuickStep({ phase: 'drafts', current: index + 1, total: assigned.length });
        try {
          const request = draftRequest(file, checks[file.source.uri], history[file.source.uri], { allowMissingExif });
          const result = await PhotoBrowser.prepareDraftReview(request);
          if (draftCancel.current || generation !== draftGeneration.current) break;
          preparedResults.push(result);
          setDraftOutcomes(old => ({ ...old, [file.source.uri]: { result } }));
        } catch (e) {
          if (draftCancel.current || generation !== draftGeneration.current) break;
          failedCount++;
          setDraftOutcomes(old => ({ ...old, [file.source.uri]: { error: e.message || 'Photo needs review' } }));
        }
      }

      try { await loadDrafts(); } catch { /* Inventory refresh error handled below if batch review fails */ }
      if (draftCancel.current || generation !== draftGeneration.current) {
        setDraftMessage('Preparation stopped. Any completed or partial drafts are in Saved drafts below.');
        return;
      }
      if (!preparedResults.length) {
        setDraftMessage('No drafts could be prepared. Check the photo issues below.');
        return;
      }

      setQuickStep({ phase: 'review', current: preparedResults.length, total: preparedResults.length });
      const ids = preparedResults.map(item => item.reviewId).filter(Boolean);
      setDraftReopened(old => {
        const next = { ...old };
        for (const item of preparedResults) if (item.reviewId) next[item.reviewId] = { result: item };
        return next;
      });
      setBatchSelection(ids);
      const reviewed = await PhotoBrowser.prepareBatchReview({ reviewIds: ids });
      if (draftCancel.current || generation !== draftGeneration.current) return;
      setBatchReview(reviewed);
      setDraftMessage(failedCount
        ? `Ready to apply ${reviewed.items.length} photo(s); ${failedCount} photo(s) need review below.`
        : `Ready to apply ${reviewed.items.length} photo(s). Tap Apply reviewed edits below when ready.`);
    } catch (e) {
      if (!draftCancel.current && !originalCancel.current && !String(e?.message || '').includes('cancelled')) {
        setDraftMessage(e?.message || 'Could not finish preparing this batch. Check photo access and saved drafts below.');
      } else {
        setDraftMessage('Preparation stopped.');
      }
    } finally {
      originalRunning.current = false; originalInFlight.current = false;
      setCheckingOriginal(false); setCancellingOriginal(false); setOriginalProgress(null);
      draftRunning.current = false; setDraftWorking(false); setDraftProgress(null); setQuickStep(null);
    }
  }
  const incompleteDrafts = useMemo(() => draftItems.filter(item => !item.journalEvidence && !item.hasReview), [draftItems]);
  const completedBackupCandidates = useMemo(() => draftItems.filter(item => item.journalEvidence && item.hasBackupFile && item.uri), [draftItems]);
  async function removeIncompleteDrafts() {
    if (batchWritingRef.current || !Capacitor.isNativePlatform()) return;
    const targets = draftItems.filter(item => !item.journalEvidence && !item.hasReview);
    if (!targets.length) return;
    await runDraftOperation(draftRunning, setDraftWorking, async () => {
      draftCancel.current = false;
      setCleaningIncomplete(true);
      setBatchSelection([]); setBatchReview(null); setDraftMessage('');
      let removed = 0;
      const orphans = [];
      try {
        for (const [index, item] of targets.entries()) {
          if (draftCancel.current) break;
          setDraftProgress({ current: index + 1, total: targets.length });
          try {
            await PhotoBrowser.discardDraftReview({ reviewId: item.reviewId, uri: item.uri });
            removed++;
          } catch {
            orphans.push(item);
          }
        }
        if (!draftCancel.current && orphans.length > 0 && window.confirm(
          `${orphans.length} incomplete preparation(s) belong to photos that were later edited, renamed, or moved.\n\nForce-remove these orphaned incomplete preparations to free storage?\n(Completed drafts and write records are never touched.)`
        )) {
          let stillFailed = 0;
          for (const [index, item] of orphans.entries()) {
            if (draftCancel.current) break;
            setDraftProgress({ current: index + 1, total: orphans.length });
            try {
              await PhotoBrowser.discardDraftReview({ reviewId: item.reviewId, forceIncomplete: true, confirmed: true });
              removed++;
            } catch {
              stillFailed++;
            }
          }
          await loadDrafts();
          setDraftMessage(`Removed ${removed} incomplete preparation(s)${stillFailed ? `; ${stillFailed} could not be removed` : ''}.`);
        } else {
          await loadDrafts();
          setDraftMessage(`Removed ${removed} incomplete preparation(s)${orphans.length ? `; ${orphans.length} retained (photo changed since preparation)` : ''}.`);
        }
      } catch {
        setDraftMessage('Could not refresh saved drafts after cleanup.');
      } finally {
        setCleaningIncomplete(false);
        setDraftProgress(null);
      }
    });
  }
  async function removeCompletedBackups() {
    if (batchWritingRef.current || !Capacitor.isNativePlatform()) return;
    const targets = draftItems.filter(item => item.journalEvidence && item.hasBackupFile && item.uri);
    if (!targets.length) return;
    if (!window.confirm(`Check and remove saved original backups for up to ${targets.length} completed photo edit(s)?\n\n• Each edited photo is verified before its backup is deleted.\n• Any interrupted or unverified edit keeps its backup.\n• Removed backups cannot be restored afterwards.`)) return;
    await runDraftOperation(draftRunning, setDraftWorking, async () => {
      draftCancel.current = false;
      setCleaningCompletedBackups(true);
      setBatchSelection([]); setBatchReview(null); setDraftMessage('');
      let cleaned = 0, skipped = 0;
      try {
        for (const [index, item] of targets.entries()) {
          if (draftCancel.current) break;
          setDraftProgress({ current: index + 1, total: targets.length });
          try {
            const recovery = await PhotoBrowser.inspectWriteRecovery({ reviewId: item.reviewId, uri: item.uri });
            if (recovery?.state === 'COMMITTED' || recovery?.state === 'COMMITTED_CLEANUP_STARTED') {
              await PhotoBrowser.finishWriteRecovery({ reviewId: item.reviewId, uri: item.uri, action: 'cleanup-committed', confirmed: true, ...recovery });
              cleaned++;
            } else {
              skipped++;
            }
          } catch {
            skipped++;
          }
        }
        setDraftReopened({});
        await loadDrafts();
        setDraftMessage(`Removed ${cleaned} verified backup(s)${skipped ? `; ${skipped} kept for review or recovery` : ''}.`);
      } catch {
        setDraftMessage('Could not refresh saved drafts after backup cleanup.');
      } finally {
        setCleaningCompletedBackups(false);
        setDraftProgress(null);
      }
    });
  }
  const checkableDrafts = useMemo(() => draftItems.filter(item => !item.journalEvidence && item.hasReview && item.uri), [draftItems]);
  const checkedDraftIds = useMemo(() => draftItems.filter(item => !item.journalEvidence && draftReopened[item.reviewId]?.result).map(item => item.reviewId), [draftItems, draftReopened]);
  async function checkAllSavedDrafts() {
    if (batchWritingRef.current || !Capacitor.isNativePlatform()) return;
    const eligible = draftItems.filter(item => !item.journalEvidence && item.hasReview && item.uri);
    if (!eligible.length) return;
    await runDraftOperation(draftRunning, setDraftWorking, async () => {
      const generation = draftGeneration.current;
      draftCancel.current = false;
      setCheckingAllDrafts(true);
      setBatchReview(null); setBatchHistory(null); setDraftMessage('');
      let ok = 0, failed = 0;
      try {
        for (const [index, item] of eligible.entries()) {
          if (draftCancel.current || generation !== draftGeneration.current) break;
          setDraftProgress({ current: index + 1, total: eligible.length });
          try {
            const result = await PhotoBrowser.reopenDraftReview({ reviewId: item.reviewId, uri: item.uri });
            if (draftCancel.current || generation !== draftGeneration.current) break;
            ok++;
            setDraftReopened(old => ({ ...old, [item.reviewId]: { result } }));
          } catch (e) {
            if (draftCancel.current || generation !== draftGeneration.current) break;
            failed++;
            setBatchSelection(old => old.filter(id => id !== item.reviewId));
            setDraftReopened(old => ({ ...old, [item.reviewId]: { error: e.message || 'Could not check draft.' } }));
          }
        }
        if (draftCancel.current) setDraftMessage('Draft check stopped.');
        else if (generation === draftGeneration.current) setDraftMessage(`Checked ${ok} draft(s)${failed ? `; ${failed} needed review` : ''}.`);
      } finally {
        setCheckingAllDrafts(false);
        setDraftProgress(null);
      }
    });
  }
  async function manageDraft(item, action) {
    if (batchWritingRef.current || !Capacitor.isNativePlatform()) return;
    await runDraftOperation(draftRunning, setDraftWorking, async () => {
      if (action !== 'check') setBatchSelection([]);
      else setDraftReopened(old => { const next = { ...old }; delete next[item.reviewId]; return next; });
      setBatchReview(null); setBatchHistory(null); setDraftMessage('');
      try {
        if (action === 'remove') {
          await PhotoBrowser.discardDraftReview({ reviewId: item.reviewId, uri: item.uri });
          setDraftReopened(old => { const next = { ...old }; delete next[item.reviewId]; return next; });
          await loadDrafts();
        } else if (action === 'inspect-recovery') {
          const recovery = await PhotoBrowser.inspectWriteRecovery({ reviewId: item.reviewId, uri: item.uri });
          setDraftReopened(old => ({ ...old, [item.reviewId]: { recovery } }));
        } else {
          const result = await PhotoBrowser.reopenDraftReview({ reviewId: item.reviewId, uri: item.uri });
          setDraftReopened(old => ({ ...old, [item.reviewId]: { result } }));
        }
      } catch (e) {
        if (action === 'remove') setDraftMessage(e.message || 'Could not remove draft.');
        else {
          if (action === 'check') setBatchSelection(old => old.filter(id => id !== item.reviewId));
          setDraftReopened(old => ({ ...old, [item.reviewId]: { error: e.message || 'Could not check draft.' } }));
        }
      }
    });
  }
  async function refreshWriteGallery(item, recovery) {
    if (draftOperationBusy() || !recovery || !Capacitor.isNativePlatform()) return;
    draftRunning.current = true; setDraftWorking(true); setDraftMessage('');
    try {
      const result = await PhotoBrowser.refreshWriteGallery({ reviewId: item.reviewId, uri: item.uri, state: recovery.state });
      setDraftMessage(result.gallery === 'SCANNED' ? 'Gallery scan completed.' : 'Gallery refresh could not be confirmed; it may still show old details.');
    } catch (e) { setDraftMessage(e.message || 'Could not refresh the gallery. Check the write record again.'); }
    finally { draftRunning.current = false; setDraftWorking(false); }
  }
  async function finishRecovery(item, recovery, action) {
    if (draftOperationBusy() || !recovery || !Capacitor.isNativePlatform()) return;
    const message = action === 'restore'
      ? `Restore the saved original for ${item.name || 'this photo'}? This replaces the photo's current contents, including any later changes. The file's modified date may change. The backup will be kept.`
      : action === 'cleanup'
        ? `Remove the saved backup and working copies for ${item.name || 'this photo'}? The app will first check the original photo. You will no longer be able to restore from this backup; a small record will remain.`
        : action === 'cleanup-committed'
          ? `Remove the original backup and working copies for ${item.name || 'this photo'}? The app will first check that the edited photo matches the verified result. You will no longer be able to restore the original from this backup; a small record will remain.`
          : `Close the unfinished write for ${item.name || 'this photo'}? The app will first check that the photo still matches the original backup.`;
    if (!window.confirm(message)) return;
    setBatchSelection([]); setBatchReview(null); setBatchHistory(null);
    draftRunning.current = true; setDraftWorking(true); setDraftMessage('');
    try {
      const finish = mutationId => PhotoBrowser.finishWriteRecovery({ reviewId: item.reviewId, uri: item.uri, action, confirmed: true, ...recovery, mutationId });
      const result = action === 'restore' ? await mutateReviewedSources('restore', [item], finish) : await finish();
      setDraftReopened(old => { const next = { ...old }; delete next[item.reviewId]; return next; });
      setDraftMessage(action === 'restore' ? `Original photo restored and checked. The backup is retained. ${result.gallery === 'SCANNED' ? 'Gallery scan completed.' : 'Gallery refresh could not be confirmed; it may still show old details.'}` : action === 'cleanup' || action === 'cleanup-committed' ? 'Private backup and working copies removed. A small record is retained.' : 'Unstarted write closed. The backup is retained.');
      await loadDrafts();
    } catch (e) {
      setDraftReopened(old => ({ ...old, [item.reviewId]: { error: e.message || 'Recovery could not finish. Check the photo again.' } }));
    } finally { draftRunning.current = false; ownSourceMutation.current = false; setDraftWorking(false); }
  }
  async function resolvePhotoZones() {
    if (pairingIncomplete) return;
    if (!hasConfirmedPhotoZone) { setError('Confirm a batch or session timezone before resolving photo times.'); return; }
    const generation = ++zoneGeneration.current;
    setResolvingZones(true); setError(''); setZoneResults({}); setZoneChoices({});
    const next = {};
    for (const photo of photos) {
      if (generation !== zoneGeneration.current) return;
      const view = photoView(photo), session = sessionLookup.get(view.chosen)?.session;
      const zone = zoneForSession(session), wallTime = view.corrected;
      if (!wallTime || !zone.confirmed) continue;
      try { next[photo.uri] = { ...await PhotoBrowser.resolveWallTime({ wallTime, zone: zone.zone, confirmed: true }), zone: zone.zone, wallTime }; }
      catch { next[photo.uri] = { status: 'invalid', candidates: [], zone: zone.zone, wallTime }; }
    }
    if (generation === zoneGeneration.current) { setZoneResults(next); setResolvingZones(false); }
  }
  async function recheck() {
    const requested = snapshot;
    if (!requested) return;
    try {
      const result = await PhotoBrowser.recheck({ sources: requested.files.map(file => file.source) });
      if (snapshotRef.current === requested) {
        const states = normalizeSourceRechecks(requested.files, result.results);
        setRechecks(states);
        const changed = new Set(Object.keys(states).filter(uri => states[uri] !== 'no metadata change observed'));
        if (changed.size) {
          requireRescan(changed, 'Some sources changed or could not be checked. Their previous fingerprints were cleared; rescan before review.');
          originalGeneration.current++;
          setOriginalChecks(old => Object.fromEntries(Object.entries(old).filter(([uri]) => !changed.has(uri))));
          setOriginalComparisons(old => Object.fromEntries(Object.entries(old).filter(([uri]) => !changed.has(uri))));
          if (originalRunning.current) { setCancellingOriginal(true); PhotoBrowser.cancelOriginalAccess().catch(() => {}); }
        }
      }
    } catch (e) {
      if (snapshotRef.current === requested) {
        requireRescan(new Set(requested.files.map(file => file.source.uri)));
        originalGeneration.current++; setOriginalChecks({}); setOriginalComparisons({});
        setRechecks(normalizeSourceRechecks(requested.files, []));
        if (originalRunning.current) { setCancellingOriginal(true); PhotoBrowser.cancelOriginalAccess().catch(() => {}); }
        setError('Could not recheck sources; previous fingerprints were cleared. Rescan before review.');
      }
    }
  }
  const activeWorkspace = workspaces.find(item => item.id === activeWorkspaceId) || null;
  const hasOpenWorkspace = sessions.length > 0 || photos.length > 0 || Boolean(rememberedBatch);
  return <main>
    <header><div className="brand-head"><img src={iconUrl} alt="" className="app-mark" width="38" height="38"/><div><div className="eyebrow">OFFLINE · {writeAvailable ? 'EXIF EDITOR' : 'EARLY PREVIEW'}</div><h1>Photo Metadata Editor</h1></div></div><p>{Capacitor.isNativePlatform() ? 'Bring your dive sessions and photos together, then review every change before editing.' : 'Preview dive sessions here. Photo selection and editing are available in the Android app.'}</p></header>
    {rescanRequired.size > 0 && <section className="panel" role="alert"><strong>Rescan required</strong><p>{rescanRequired.size} photo(s) changed or could not be verified. Rescan before creating another review; affected photos will remain unassigned for review.</p>{canRescanFolder && <button onClick={() => resumeFolder()} disabled={scanning || updatingAccess}>Rescan current folder</button>}{canRescanPhotos && <button onClick={() => resumePhotos()} disabled={scanning || updatingAccess}>Rescan selected photos</button>}{!canRescanFolder && !canRescanPhotos && <p>Select the photos or folder again to rescan.</p>}</section>}
    <section className="panel"><div className="section-head"><div><h2>Sessions</h2><p>Import DiveFrame data or add a session by hand.</p></div><span className="count">{sessions.length}</span></div>
      <div className="actions">{Capacitor.isNativePlatform() ? <button className="primary" disabled={!!pendingImport || !!nativeImport} onClick={selectSessionJson}>Import session data</button> : <label className="button primary">Import session data<input type="file" accept="application/json,.json" disabled={!!pendingImport} onChange={importFile}/></label>}<button onClick={() => { if (manual) { setManual(false); setEditingKey(null); setError(''); } else beginSessionEdit(); }}>{manual ? 'Cancel' : 'Add session manually'}</button><button type="button" disabled={!hasOpenWorkspace || scanning || updatingAccess || draftWorking} onClick={() => saveWorkspaceSet()}>Save current</button><button type="button" disabled={!hasOpenWorkspace || scanning || updatingAccess || draftWorking || !!pendingImport || !!nativeImport} onClick={clearOpenedWorkspace}>Clear opened</button></div>
      {(workspaces.length > 0 || hasOpenWorkspace) && <details className="saved-workspaces"><summary>Saved session sets · {workspaces.length}{activeWorkspace ? ` · active: ${activeWorkspace.name}` : ''}</summary>
        <div className="workspace-save-bar"><input type="text" aria-label="Saved session set name" placeholder="Set name (optional)" maxLength="80" value={workspaceName} onChange={e => setWorkspaceName(e.target.value)}/><button type="button" disabled={!hasOpenWorkspace || scanning || updatingAccess || draftWorking} onClick={() => saveWorkspaceSet({ asNew: true })}>Save as new</button></div>
        {workspaces.length === 0 ? <small>Save opened sessions and manual photo assignments here so you can clear or switch sets without losing grouping.</small> : <ul className="workspace-list">{workspaces.map(ws => <li key={ws.id} className={ws.id === activeWorkspaceId ? 'active' : undefined}><div className="workspace-meta"><strong>{ws.name}</strong><span>{ws.sessions.length} session(s) · {Object.keys(ws.batch?.moves || {}).length} manual move(s){ws.batch?.sources?.length ? ` · ${ws.batch.sources.length} photo(s)` : ''}</span></div><div className="workspace-actions"><button type="button" disabled={scanning || updatingAccess || draftWorking || !!pendingImport || !!nativeImport} onClick={() => loadWorkspaceSet(ws)}>Load</button><button type="button" disabled={!hasOpenWorkspace || scanning || updatingAccess || draftWorking} onClick={() => saveWorkspaceSet({ targetId: ws.id })}>Overwrite</button><button type="button" disabled={scanning || updatingAccess || draftWorking} onClick={() => deleteWorkspaceSet(ws)}>Delete</button></div></li>)}</ul>}
      </details>}
      {nativeImport && !pendingImport?.nativeId && <p role="status">Session import pending. <button onClick={() => { if (!importSettling.current) { setNotice('Import cancelled.'); finishNativeImport(nativeImport.id); } }}>Cancel pending import</button></p>}
      {pendingImport && <div className="import-choice" role="region" aria-labelledby="import-choice-title"><strong id="import-choice-title">{sessions.length ? 'Replace existing sessions?' : 'Import sessions?'}</strong>{sessions.length > 0 && <p>Replace removes the current sessions, their local edits and manual photo assignments. Append keeps them and checks for duplicate dives.</p>}<div className="actions"><button className="primary" onClick={() => finishImportChoice('replace')}>{sessions.length ? 'Replace sessions' : 'Import sessions'}</button>{sessions.length > 0 && <button onClick={() => finishImportChoice('append')}>Append sessions</button>}<button onClick={() => finishImportChoice('cancel')}>Cancel</button></div></div>}
      {error && <p className="error" role="alert">{error}</p>}
      {notice && <p role="status">{notice}</p>}
      {duplicateReviews.length > 0 && <div className="duplicate-reviews"><h3>Duplicate records</h3><p>Existing sessions are kept unless you choose to replace them.</p>{duplicateReviews.map(diff => <details key={diff.currentKey}><summary>{diff.incoming.site || 'Session'} · {diff.changes.length} difference(s){diff.locallyEdited ? ' · local edits' : ''}</summary>{diff.changes.length === 0 ? <p>No displayed field differences.</p> : <ul>{diff.changes.map(change => <li key={change.field}><strong>{change.field}</strong><br/>Current: {JSON.stringify(change.current)}<br/>Imported: {JSON.stringify(change.incoming)}</li>)}</ul>}<button onClick={() => replaceImported(diff)}>Replace with imported record</button></details>)}</div>}
      {manual && <form id="session-editor" onSubmit={saveSession} className="form"><label>Site or session name<input required value={name} onChange={e => setName(e.target.value)} maxLength="200"/></label><div className="form-row"><label>Local start time (optional)<input type="datetime-local" value={start} onChange={e => setStart(e.target.value)}/></label><label>Duration in minutes (optional)<input type="number" min="0" step="any" value={duration} onChange={e => setDuration(e.target.value)}/></label></div><div className="form-row"><label>Latitude (optional)<input type="number" step="any" value={latitude} onChange={e => setLatitude(e.target.value)}/></label><label>Longitude (optional)<input type="number" step="any" value={longitude} onChange={e => setLongitude(e.target.value)}/></label></div><label>Description (optional)<textarea value={description} onChange={e => setDescription(e.target.value)} maxLength="10000"/></label><button className="primary" type="submit">{editingKey ? 'Save local changes' : 'Add session'}</button></form>}
      {sessions.length === 0 ? <div className="empty"><strong>No sessions yet</strong><span>Your imported data stays on this device.</span></div> : <ul className="sessions">{sessions.map((s, i) => <li key={`${s.origin.sourceId ?? 'manual'}-${s.origin.recordId}-${i}`} className="session-item"><div className="session-main"><div className="session-title-row"><strong>{s.site || `Session ${s.number ?? i + 1}`}</strong><span className="badge">{s.start.basis === 'local_unverified' ? 'Local time needs confirmation' : s.start.basis === 'unknown' ? 'Time needs review' : s.start.basis.replace('_', ' ')}</span></div><span className="session-meta">{s.start.localWallTime || s.start.instantUTC || 'Start time unknown'}{s.durationSeconds != null ? ` · ${Math.round(s.durationSeconds / 60)} min` : ''}{s.gps ? ` · GPS: ${gpsLabel(s.gps)}` : s.gpsWarning ? ` · ${s.gpsWarning}` : ''}</span>{s.description && <span className="session-desc">{s.description.length > 90 ? `${s.description.slice(0, 90)}…` : s.description}</span>}</div><div className="session-controls"><details className="session-zone"><summary>Session timezone {zoneForSession(s).source === 'session' ? zoneForSession(s).confirmed ? '· confirmed' : '· needs confirmation' : '· uses batch'}</summary><p>Enter a different IANA timezone for this session, or leave blank to use the batch setting. Confirmations must be renewed after a restart or relevant changes.</p><label>Session IANA timezone<input type="text" placeholder="Asia/Hong_Kong" value={typeof zoneSuggestions[sessionKey(s)] === 'string' ? zoneSuggestions[sessionKey(s)] : ''} onChange={e => setSessionZoneSuggestion(s, e.target.value)}/></label><label className="check"><input type="checkbox" disabled={typeof zoneSuggestions[sessionKey(s)] !== 'string' || !zoneSuggestions[sessionKey(s)].trim()} checked={zoneForSession(s).source === 'session' && zoneForSession(s).confirmed} onChange={e => setSessionZoneConfirmation(s, e.target.checked)}/> I confirm this timezone applies to this session.</label></details><div className="session-item-buttons"><button type="button" onClick={() => beginSessionEdit(s)}>Edit</button><button type="button" onClick={() => removeSession(s)}>Remove</button></div></div></li>)}</ul>}
    </section>
    <section className="panel"><div className="section-head"><div><h2>Photos</h2><p>Choose JPEG photos or an internal folder to scan without changing them. Android may grant editing access for future use.</p></div><span className="count">{photos.length}</span></div><div className="actions"><button onClick={choosePhotos} disabled={scanning || updatingAccess}>{scanning ? 'Scanning…' : 'Select photos'}</button><button onClick={chooseFolder} disabled={scanning || updatingAccess}>{scanning ? 'Scanning…' : 'Choose photo folder'}</button>{rememberedBatch?.folderUri && !activeFolderUri && <button onClick={() => resumeFolder()} disabled={scanning || updatingAccess}>Resume last folder</button>}{rememberedBatch?.folderUri && <button onClick={forgetFolder} disabled={scanning || updatingAccess}>Forget saved folder</button>}{Array.isArray(rememberedBatch?.photoUris) && rememberedBatch.photoUris.length > 0 && !activeFolderUri && !activePhotoUris.length && <button onClick={() => resumePhotos()} disabled={scanning || updatingAccess}>Resume saved photos</button>}{Array.isArray(rememberedBatch?.photoUris) && rememberedBatch.photoUris.length > 0 && <button onClick={forgetPhotos} disabled={scanning || updatingAccess}>Forget saved photos</button>}</div>{updatingAccess && <p role="status">Updating saved photo access…</p>}{error && <p className="error" role="alert">{error}</p>}{notice && <p role="status">{notice}</p>}{folder && <p className="folder">{folder}{selectionMode === 'folder' ? ' · nonrecursive scan' : ' · companion files not checked'}</p>}{orphanRaws.length > 0 && <details className="orphan-raws"><summary>{orphanRaws.length} ORF file(s) have no matching JPEG</summary><p>These files are not included in the photo preview.</p><ul>{orphanRaws.map((name, index) => <li key={`${name}-${index}`}>{name}</li>)}</ul></details>}{historyProgress && <p role="status">Checking photo {historyProgress.current} of {historyProgress.total}…</p>}
      {photos.length > 0 && <><details className="advanced-options"><summary>Time alignment, grouping &amp; clock options · {timeAlignMode === 'dive-start' ? 'First photo → dive start' : 'Camera time + clock error'} · {siteZone.trim() || deviceZone || 'not set'}</summary><div className="form">
        <label>Time alignment<select value={timeAlignMode} disabled={scanning || draftWorking} onChange={e => setTimeAlignMode(e.target.value)}>
          <option value="dive-start">Match first photo in each dive to dive start time (default)</option>
          <option value="clock-offset">Keep camera time of day (date shift + clock error)</option>
        </select></label>
        <small>{timeAlignMode === 'dive-start' ? 'Aligns the earliest photo in each dive to that dive’s start time while preserving exact intervals between photos. Per-session clock overrides still take precedence.' : 'Shifts photo dates to match dive dates and subtracts the camera clock error below.'}</small>
        <label>Align photo dates<select value={datePairing ? 'paired' : 'automatic'} disabled={scanning || draftWorking} onChange={e => updateDatePairing(e.target.value === 'paired' ? { photoUri: '', sessionId: '' } : null)}>
          <option value="automatic">Match earliest photo day to earliest dive day</option>
          <option value="paired">Pair a photo day with a dive day</option>
        </select></label>
        {datePairing && <div className="form-row">
          <label>Photo day<select value={pairedPhotoDate ? datePairing.photoUri : ''} disabled={scanning || draftWorking} onChange={e => updateDatePairing({ ...datePairing, photoUri: e.target.value, photoDate: e.target.selectedOptions[0]?.dataset.date || null })}>
            <option value="">Choose a photo</option>
            {photos.map(photo => {
              const { baseline, baselineSource } = photoFacts.get(photo);
              const date = baseline?.slice(0, 10);
              return date && !rescanRequired.has(photo.uri) && <option key={photo.uri} value={photo.uri} data-date={date}>{photo.name} · {date} · {baselineSource}</option>;
            })}
          </select></label>
          <label>Dive day<select value={pairedDiveDate ? datePairing.sessionId : ''} disabled={scanning || draftWorking} onChange={e => updateDatePairing({ ...datePairing, sessionId: e.target.value, diveDate: e.target.selectedOptions[0]?.dataset.date || null })}>
            <option value="">Choose a dated dive</option>
            {sessions.map((session, index) => {
              const date = matchingSessionWallTime(session.start, deviceZone)?.slice(0, 10);
              return date && <option key={sessionKey(session)} value={sessionKey(session)} data-date={date}>{sessionLabel(session, index)}</option>;
            })}
          </select></label>
        </div>}
        {pairingIncomplete ? <small role="status">Choose a photo and a dive with available dates to group photos and review EXIF changes. Select a reference again if its date changed.</small>
          : <small>{alignedDays === null ? 'A dated photo and dive are needed to suggest a date shift.' : `Date shift: ${alignedDays > 0 ? '+' : ''}${alignedDays} day(s).`}</small>}
        <small>Filename timestamps are estimates. UTC-only dive times use the active timezone ({siteZone.trim() || deviceZone || 'unavailable'}). Review assignments before use.</small>
        <label>Group photos<select value={matchingMode} onChange={e => setMatchingMode(e.target.value)}><option value="sequence">Photo batches in dive order · ignore exact dive time</option><option value="clock">Closest dive clock time</option></select></label>{matchingMode === 'sequence' && <><small>For each day, the first photo batch is suggested for the first dive, the next batch for the next dive. Large gaps between photos split batches; automatic gaps use the time between dives. Review the suggestions and move photos if needed.</small><label>Minimum gap between photo batches (minutes)<input type="number" min="1" max="1440" step="any" placeholder="Automatic" value={batchGap} aria-invalid={!gapValid} onChange={e => setBatchGap(e.target.value)}/></label>{!gapValid ? <small className="error">Enter a gap from 1 to 1440 minutes, or leave it blank for automatic.</small> : gapValue === null && sequence.thresholds.size > 0 ? <small>Automatic gap: {[...new Set(sequence.thresholds.values())].sort((a,b) => a-b).join(', ')} minutes across these days.</small> : null}</>}
        <label>Camera clock error in seconds<input type="number" step="1" value={clockOffset} disabled={scanning || draftWorking} aria-invalid={!usableOffset} aria-describedby="camera-clock-help" onChange={e => updateBatchClock(e.target.value)}/></label>
        <small id="camera-clock-help" className={!usableOffset ? 'error' : undefined}>{!usableOffset ? 'Enter a whole number of seconds (use 0 for no additional clock error).' : 'Additional error in seconds. Leave at 0 for no extra shift. A positive value moves the capture time earlier.'}</small>
        <details onToggle={e => setAnchorExpanded(e.currentTarget.open)}><summary>Estimate from an anchor photo</summary><p>Choose a photo and enter its independently known actual local time. This estimates the additional clock error in whole seconds using the current date alignment. Changing the date alignment or the anchor photo's baseline clears an applied estimate.</p>{anchorExpanded && <label>Anchor photo<select value={anchorUri} onChange={e => setAnchorUri(e.target.value)}><option value="">Choose a photo</option>{photos.map(photo => <option key={photo.uri} value={photo.uri}>{photo.name}</option>)}</select></label>}{anchorPhoto && <p>Camera time used: {anchorBaseline || 'unavailable'} · {photoView(anchorPhoto).baselineSource}</p>}<label>Actual local time (YYYY-MM-DD HH:MM:SS)<input type="text" placeholder="2024-01-01 23:59:00" value={anchorActual} onChange={e => setAnchorActual(e.target.value)}/></label><p>{pairingIncomplete ? 'Complete date pairing to estimate the additional clock error.' : anchorEstimate === null ? 'Select a photo with an available camera time and enter the actual local time including seconds.' : `Estimated additional camera error: ${anchorEstimate} seconds`}</p><button type="button" disabled={anchorEstimate === null || scanning || draftWorking} onClick={() => { invalidateClockReview(); setOffset(String(anchorEstimate)); setAnchorClock({ dayShift: alignedDays, photoUri: anchorUri, baseline: anchorBaseline }); }}>Use this estimate</button></details>
        {sessions.length > 0 && <details className="session-clock"><summary>Session camera clock overrides{hasClockOverrides ? ` · ${Object.keys(sessionClockOverrides).length} set` : ''}</summary>
          <p id="session-clock-help">Leave blank to use the default time alignment. Enter whole seconds after date alignment. Positive values move capture times earlier and negative values move them later. Automatic grouping uses the batch clock. Each override applies after a photo has a session assignment.</p>
          {sessions.map((session, index) => {
            const key = sessionKey(session);
            const value = sessionClockOverrides[key]?.value ?? '';
            const override = sessionClockSeconds(value);
            const invalid = value !== '' && override === null;
            const statusId = `session-clock-status-${index}`;
            return <div key={key}>
              <label>{sessionLabel(session, index)} · Clock error in seconds<input type="text" value={value} placeholder="Use default alignment" disabled={scanning || draftWorking} aria-invalid={invalid} aria-describedby={`session-clock-help ${statusId}`} onChange={e => updateSessionClock(session, e.target.value)}/></label>
              <small id={statusId} className={invalid ? 'error' : undefined}>{invalid ? 'Enter a signed whole number of seconds or leave blank. Photos in this session need a valid value before drafting.' : override !== null && usableOffset && override !== seconds ? `This differs from the batch error of ${seconds} s.` : ''}</small>
            </div>;
          })}
        </details>}
        <label className="check"><input type="checkbox" checked={confirmedLocal} onChange={e => setConfirmedLocal(e.target.checked)}/> I have checked the imported local session times for this batch.</label>
        <div className="site-zone-controls">
          <label>Batch site IANA timezone (defaults to device timezone)<input placeholder={deviceZone || 'Asia/Hong_Kong'} value={siteZone} onChange={e => changeSiteZone(e.target.value)}/></label>
          <button type="button" disabled={!deviceZone} onClick={() => changeSiteZone(deviceZone)}>Use device timezone</button>
        </div>
        <label className="check"><input type="checkbox" checked={batchZoneConfirmed} disabled={!siteZone.trim()} onChange={e => { setConfirmedZone(e.target.checked); setConfirmedZoneRevision(e.target.checked ? zoneBatchRevision : null); }}/> I confirm this timezone applies to the selected photos and UTC sessions in this batch.</label>
        <small>Offsets and file-time values are estimates until the photo baseline is verified.</small>
        <div className="actions">
          <button onClick={resolvePhotoZones} disabled={pairingIncomplete || !hasConfirmedPhotoZone || resolvingZones}>{resolvingZones ? 'Resolving offsets…' : 'Resolve photo offsets'}</button>
          {resolvingZones && <button onClick={() => { zoneGeneration.current++; setResolvingZones(false); }}>Cancel offset resolution</button>}
          {checkingHistory ? <button onClick={() => historyController.current?.abort()}>Cancel history check</button> : <button onClick={checkHistory}>Check local edit history</button>}
        </div>
        <label className="check"><input type="checkbox" checked={mtimeEnabled} onChange={e => toggleMtimeEnabled(e.target.checked)}/> Update file modified time to match corrected capture time (where storage allows).</label>
      </div></details>
      {sessions.length > 0 && !pairingIncomplete && !assignmentPaused && photos.some(photo => !rescanRequired.has(photo.uri)) &&
        <p className="photo-drag-help">Drag a photo by its handle to a session or Unassigned, or open its thumbnail and choose an assignment.</p>}
      {sessions.length > 0 && <div className="actions" role="group" aria-label="Assignment history">
        <button type="button" disabled={!availableAssignmentChange('undo')} onClick={() => replayAssignmentChange('undo')}>Undo assignment</button>
        <button type="button" disabled={!availableAssignmentChange('redo')} onClick={() => replayAssignmentChange('redo')}>Redo assignment</button>
      </div>}
      <PhotoAssignmentDrag onDrop={dropPhoto}>{startDrag => groups.map(group => {
        const groupItems = grouped.get(group.key);
        let timeSpan = '';
        if (group.key !== '' && groupItems.length > 0) {
          const times = groupItems.map(item => item.view.corrected?.slice(11, 16)).filter(Boolean).sort();
          if (times.length > 0) timeSpan = times[0] === times[times.length - 1] ? ` (${times[0]})` : ` (${times[0]}–${times[times.length - 1]})`;
        }
        return <details className="photo-group" data-photo-group={group.key} key={group.key} open={group.key === '' || groupItems.length > 0}>
          <summary>{group.label} · {groupItems.length}{timeSpan}</summary>
          {group.key === '' && sessions.length > 0 && groupItems.length > 0 && !pairingIncomplete && !assignmentPaused && <div className="bulk-assign-bar">
            <select aria-label="Move all unassigned photos" value="" onChange={e => assignAllUnassigned(e.target.value)}>
              <option value="">Move all {groupItems.length} unassigned photo(s) to…</option>
              {sessions.map((session, i) => <option key={sessionKey(session)} value={sessionKey(session)}>{sessionLabel(session, i)}</option>)}
            </select>
          </div>}
          <PhotoGrid items={groupItems} selected={selectedPhotoUri} label={group.label} startDrag={startDrag} canDrag={photo => sessions.length > 0 && canChangeAssignment(photo)} onSelect={uri => { if (selectedPhotoUri === uri) photoDetailRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' }); else setSelectedPhotoUri(uri); }}/>
        </details>;
      })}</PhotoAssignmentDrag>
      {selectedPhoto && (() => {
        const photo = selectedPhoto, v = selectedView;
        const manualMove = Object.prototype.hasOwnProperty.call(moves, photo.uri);
        const matchedWindow = windows.find(item => item.id === v.chosen);
        const selectedSession = sessions.find(item => sessionKey(item) === v.chosen);
        const activeZone = zoneForSession(selectedSession);
        const zoneResult = zoneResults[photo.uri];
        const activeZoneResult = activeZone.confirmed && zoneResult?.zone === activeZone.zone && zoneResult.wallTime === v.corrected ? zoneResult : null;
        let time = null;
        if (v.corrected) { try { time = wallTimeNanoseconds(v.corrected); } catch { time = null; } }
        const outside = matchingMode === 'clock' && manualMove && matchedWindow && time !== null && (time < matchedWindow.startNs - 900_000_000_000n || time > matchedWindow.endNs + 900_000_000_000n);
        return <section className="photo-detail" ref={photoDetailRef} aria-label="Selected photo details" aria-live="polite">
          <div className="photo-detail-head"><div><h3>Selected photo</h3><strong>{photo.name}</strong></div><button type="button" onClick={() => setSelectedPhotoUri('')}>Close details</button></div>
          <div className="photo-detail-body"><Thumbnail key={photo.uri} uri={photo.uri}/><div className="photo-detail-fields">
            <span>Current: {photo.captureTime || 'unknown'}{photo.subseconds ? `.${photo.subseconds}` : ''} · {photo.companion}</span>
            {photo.gpsWarning && <span>{photo.gpsWarning}</span>}
            {(photo.cameraMake || photo.cameraModel) && <span>Camera: {[photo.cameraMake, photo.cameraModel].filter(Boolean).join(' ')}</span>}
            {photo.captureTime && photo.digitizedTime && photo.captureTime !== photo.digitizedTime && <span>EXIF digitized time differs: {photo.digitizedTime} · review required</span>}
            <span>{v.chosen ? 'Clock estimate' : 'Grouping time estimate'} ({v.baselineSource}): {(v.chosen ? v.corrected : v.groupingTime) || 'unavailable'}</span>
            {renameEnabled && selectionMode === 'folder' && v.chosen && v.corrected && renameTemplateCheck.valid && (() => {
              const single = planRenames([{
                id: photo.uri,
                name: photo.name,
                correctedTime: v.corrected,
                site: selectedSession?.site || '',
                baselineVerified: true,
                companionState: photo.companion === 'none found' ? 'none' : photo.companion === 'ORF candidate' ? 'verified' : 'ambiguous',
                companionName: photo.companion === 'ORF candidate' ? (photo.companionName || null) : null,
                pairRecoveryCapable: true,
              }], occupiedNames, { template: activeRenameTemplate })[0];
              return single && <span>Planned filename: {single.status === 'planned' ? `${single.jpeg}${single.raw ? ` (+ ${single.raw})` : ''}` : single.status === 'unchanged' ? 'unchanged' : single.reason}</span>;
            })()}
            {sessionClockOverrides[v.chosen] && <span>{v.override === null ? 'Check the batch and session camera clock errors.' : `Session camera clock error: ${v.override} s.`}</span>}
            {activeZoneResult?.status === 'unique' && <span>Site offset ({activeZone.zone}): {offsetLabel(activeZoneResult.candidates[0].offsetMinutes)}.</span>}
            {activeZoneResult?.status === 'gap' && <span>This wall time does not exist in the confirmed zone. Choose a valid time before editing.</span>}
            {activeZoneResult?.status === 'ambiguous' && <label>Repeated wall time: choose an offset <select value={zoneChoices[photo.uri] || ''} onChange={e => choosePhotoZoneOccurrence(photo.uri, e.target.value)}><option value="">Choose an occurrence</option>{activeZoneResult.candidates.map(candidate => <option key={candidate.epochMillis} value={String(candidate.epochMillis)}>{offsetLabel(candidate.offsetMinutes)}</option>)}</select></label>}
            {activeZoneResult?.status === 'invalid' && <span>Time or timezone could not be resolved.</span>}
            <details className="baseline-review"><summary>Review original camera time</summary>
              <p>The faint date is an example, not a time read from the photo. Use independent evidence to enter the original camera time. Matching file size and modification time is only a hint; this does not authorize editing.</p>
              {photo.embeddedBaseline && <p>Embedded value to review: {photo.embeddedBaseline}{photo.embeddedSubseconds ? `.${photo.embeddedSubseconds}` : ''}</p>}
              <label>Original time (YYYY-MM-DDTHH:MM:SS)<input type="text" placeholder="2000-01-01T00:00:00" value={baselineDrafts[photo.uri]?.wallTime || ''} onChange={e => setBaselineDrafts(old => ({ ...old, [photo.uri]: { ...old[photo.uri], wallTime: e.target.value } }))}/></label>
              <label className="check"><input type="checkbox" checked={baselineDrafts[photo.uri]?.acknowledged === true} onChange={e => setBaselineDrafts(old => ({ ...old, [photo.uri]: { ...old[photo.uri], acknowledged: e.target.checked } }))}/> I verified this is the original camera time.</label>
              <button onClick={() => saveBaseline(photo)}>Confirm for review</button>
              {baselineErrors[photo.uri] && <span className="error">{baselineErrors[photo.uri]}</span>}
              {baselines[photo.uri] && <><span>Original time recorded for this review.</span><button onClick={() => { setBaselines(old => { const next = { ...old }; delete next[photo.uri]; return next; }); setConfirmedZone(false); }}>Clear reviewed time</button></>}
            </details>
            <label>Assignment <select value={v.chosen} disabled={!canChangeAssignment(photo)} onChange={e => reassignPhoto(photo, e.target.value, v.chosen)}>
              <option value="">Unassigned</option>
              {sessions.map((session, i) => <option key={sessionKey(session)} value={sessionKey(session)}>{sessionLabel(session, i)}</option>)}
            </select></label>
            {outside && <span>Outside this session's padded time window.</span>}
            {pairingIncomplete ? <span>Complete date pairing to assign photos.</span> : rescanRequired.has(photo.uri) ? <span>Rescan this photo before changing its assignment.</span> : manualMove ? <button disabled={!canChangeAssignment(photo)} onClick={() => resetAssignment(photo)}>Reset to suggestion</button> : v.suggestion.status === 'suggested' ? <span>Suggested by {v.suggestion.method} from {v.baselineSource}; review before use.</span> : v.suggestion.status === 'ambiguous' ? <span>The grouping is ambiguous; choose a dive manually.</span> : <span>No suggested dive; choose one manually if appropriate.</span>}
            <span className="badge">{historyLabel(photo, history[photo.uri])}</span>
            {history[photo.uri]?.candidates?.length > 0 && <ul>{history[photo.uri].candidates.map((candidate, i) => <li key={candidate.id || i}>Possible baseline: {candidate.originalFileName || 'name unknown'} · {candidate.originalCaptureTime || 'time unknown'}</li>)}</ul>}
          </div></div>
        </section>;
      })()}</>}
    </section>
    <section className="panel"><h2>Review changes</h2>{error && <p className="error" role="alert">{error}</p>}{(() => {
      const assignedPhotoCount = photoAssignments.filter(item => item.chosen !== '').length;
      const activeZoneLabel = siteZone.trim() || deviceZone || 'not set';
      const usingDeviceDefault = !siteZone.trim() || siteZone.trim() === deviceZone;
      return <>
        <div className="quick-summary">
          <span><strong>{assignedPhotoCount}</strong> of {photos.length} assigned</span>
          <span>Time: <strong>{timeAlignMode === 'dive-start' ? 'First photo → dive start' : 'Camera time + clock error'}</strong></span>
          <span>Timezone: <strong>{activeZoneLabel}</strong>{usingDeviceDefault && deviceZone ? ' (device)' : ''}</span>
          {renameEnabled && selectionMode === 'folder' && <span>Rename: <strong>ON</strong></span>}
          {mtimeEnabled && <span>Update mtime: <strong>ON</strong></span>}
          {autoCleanupBackup && <span>Auto-clean backup: <strong>ON</strong></span>}
        </div>
        <div className="form">
          <div className="site-zone-controls">
            <label>Dive site timezone (device default)<input placeholder={deviceZone || 'Asia/Hong_Kong'} value={siteZone} disabled={draftWorking} onChange={e => changeSiteZone(e.target.value)}/></label>
            <button type="button" disabled={!deviceZone || draftWorking} onClick={() => changeSiteZone(deviceZone)}>Use device timezone</button>
          </div>
          <label>EXIF GPS policy<select value={gpsMode} disabled={draftWorking} onChange={e => setGpsMode(e.target.value)}><option value="replace">Replace EXIF GPS with session coordinates</option><option value="keep">Keep existing EXIF GPS</option></select></label>
          <label className="check"><input type="checkbox" disabled={draftWorking} checked={allowMissingExif} onChange={e => toggleAllowMissingExif(e.target.checked)}/> Allow missing EXIF data in original photos (use estimated or dive start time and dismiss missing-EXIF warnings)</label>
          {writeAvailable && <label className="check"><input type="checkbox" disabled={draftWorking} checked={mtimeEnabled} onChange={e => toggleMtimeEnabled(e.target.checked)}/> Update file modified time to match corrected capture time (where storage allows)</label>}
          {writeAvailable && <label className="check"><input type="checkbox" disabled={draftWorking} checked={autoCleanupBackup} onChange={e => toggleAutoCleanupBackup(e.target.checked)}/> Remove original backup automatically after each verified edit (saves storage; cannot restore afterwards)</label>}
          <div className="rename-config">
            <label className="check"><input type="checkbox" checked={renameEnabled} disabled={selectionMode === 'files' || draftWorking} onChange={e => toggleRenameEnabled(e.target.checked)}/> Rename photos after applying edits (JPEG + matching ORF · folder selection only)</label>
            {selectionMode === 'files' && <small>Choose a photo folder to enable filename renaming.</small>}
            {renameEnabled && selectionMode === 'folder' && (() => {
              const samplePhoto = photos.find(p => photoView(p).chosen !== '') || photos[0] || null;
              const sampleView = samplePhoto ? photoView(samplePhoto) : null;
              const sampleSession = sampleView && sampleView.chosen !== '' ? sessionLookup.get(sampleView.chosen)?.session : null;
              const sampleTime = sampleView?.corrected || (sampleSession ? diveStartWallTime(sampleSession, siteZone.trim() || deviceZone, deviceZone) : null) || '2025-12-03T10:00:00';
              const sampleInput = {
                id: 'sample',
                name: samplePhoto?.name || 'P4170211.JPG',
                correctedTime: sampleTime,
                site: sampleSession?.site || 'Blue Corner',
                baselineVerified: true,
                companionState: samplePhoto?.companion === 'ORF candidate' ? 'verified' : samplePhoto ? 'none' : 'verified',
                companionName: samplePhoto ? (samplePhoto.companion === 'ORF candidate' ? samplePhoto.companionName : null) : 'P4170211.ORF',
                pairRecoveryCapable: true,
              };
              const samplePlan = renameTemplateCheck.valid ? planRenames([sampleInput], [], { template: activeRenameTemplate })[0] : null;
              return <div className="rename-template-box">
                <label>Filename format<select value={renamePreset} disabled={draftWorking} onChange={e => changeRenamePreset(e.target.value)}>
                  {RENAME_PRESETS.map(preset => <option key={preset.id} value={preset.id}>{preset.label}</option>)}
                  <option value="custom">Custom template…</option>
                </select></label>
                {renamePreset === 'custom' && <>
                  <label>Custom template (without extension)<input type="text" value={customRenameTemplate} disabled={draftWorking} maxLength="120" placeholder="IMG_{YYYY}{MM}{DD}_{HH}{mm}{ss}_{seq3}" onChange={e => changeCustomRenameTemplate(e.target.value)}/></label>
                  <div className="token-chips" aria-label="Insert filename token">{RENAME_TOKENS.map(token => <button key={token} type="button" disabled={draftWorking} onClick={() => changeCustomRenameTemplate(customRenameTemplate + token)}>{token}</button>)}</div>
                </>}
                {!renameTemplateCheck.valid
                  ? <small className="error">{renameTemplateCheck.reason}</small>
                  : samplePlan?.status === 'skip'
                    ? <small className="error">{samplePlan.reason}</small>
                    : <small>Preview: <strong>{sampleInput.name}</strong> → <strong>{samplePlan?.jpeg}</strong>{samplePlan?.raw ? ` (+ ${samplePlan.raw})` : ''}</small>}
              </div>;
            })()}
          </div>
          <small>Android may hide existing EXIF GPS coordinates in the preview until verified original access runs.</small>
        </div>
        <div className="actions">
          {Capacitor.isNativePlatform() && <button className="primary review-cta" onClick={prepareAndReviewAll} disabled={!assignedPhotoCount || pairingIncomplete || rescanRequired.size > 0 || draftWorking || checkingOriginal || scanning || updatingAccess}>{quickStep ? 'Preparing…' : `Prepare & Review ${assignedPhotoCount} photo(s)`}</button>}
          {quickStep && <button type="button" onClick={stopQuickPrepare}>Stop</button>}
          <button className={Capacitor.isNativePlatform() ? undefined : 'primary review-cta'} onClick={() => review()} disabled={!photos.length || pairingIncomplete || rescanRequired.size > 0 || draftWorking}>Preview changes &amp; continue</button>
          {snapshot && <><button onClick={recheck}>Recheck sources</button><button onClick={checkStorage}>Check storage</button></>}
        </div>
        {quickStep && <p role="status">{quickStep.phase === 'access' ? `Step 1/3 · Checking original photo access${originalProgress ? ` (${originalProgress.current} of ${originalProgress.total})` : ''}…` : quickStep.phase === 'drafts' ? `Step 2/3 · Preparing verified draft ${quickStep.current} of ${quickStep.total}…` : `Step 3/3 · Reviewing ${quickStep.total} prepared photo(s) for Apply…`}</p>}
      </>;
    })()}{snapshot && (() => {
      const assignedFiles = snapshot.files.filter(file => file.status !== 'unassigned');
      const tzIssues = assignedFiles.filter(file => file.offsetAction === 'unresolved');
      const ambiguousFiles = tzIssues.filter(file => file.zoneStatus === 'ambiguous' && file.zoneCandidates?.length > 0);
      const missingExifFiles = !allowMissingExif ? assignedFiles.filter(file => file.missingExifCaptureTime) : [];
      return <>
        {tzIssues.length > 0 && <div className="issue-box" role="region" aria-label="Timezone issues">
          <strong>{tzIssues.length} photo(s) need a timezone or repeated-time choice</strong>
          <p>{ambiguousFiles.length > 0 ? 'Some capture times fall in a daylight-saving repeated hour. Choose an occurrence below, or pick the earlier offset for all.' : 'Enter a valid IANA timezone or use your device timezone below.'}</p>
          <div className="actions">
            {deviceZone && <button type="button" onClick={applyDeviceTimezoneNow}>Use device timezone ({deviceZone})</button>}
            {ambiguousFiles.length > 0 && <button type="button" onClick={useEarlierOffsetForAllAmbiguous}>Use earlier offset for all ({ambiguousFiles.length})</button>}
          </div>
          {ambiguousFiles.length > 0 && <ul>{ambiguousFiles.map(file => <li key={file.source.uri}><span>{file.source.name} · {file.estimatedTime}</span><select aria-label={`Choose offset for ${file.source.name}`} value={zoneChoices[file.source.uri] || ''} onChange={e => choosePhotoZoneOccurrence(file.source.uri, e.target.value)}><option value="">Choose an occurrence</option>{file.zoneCandidates.map(c => <option key={c.epochMillis} value={String(c.epochMillis)}>{offsetLabel(c.offsetMinutes)}</option>)}</select></li>)}</ul>}
        </div>}
        {missingExifFiles.length > 0 && <div className="issue-box" role="region" aria-label="Missing EXIF data">
          <strong>{missingExifFiles.length} assigned photo(s) are missing EXIF capture time</strong>
          <p>Allow missing EXIF data to write estimated or dive-start timestamps and dismiss missing-EXIF warnings.</p>
          <div className="actions"><button type="button" onClick={() => toggleAllowMissingExif(true)}>Allow missing EXIF &amp; dismiss warnings</button></div>
        </div>}
        <p>{snapshot.files.length} photo(s) · {assignedFiles.length} assigned · backup: {bytesLabel(snapshot.backup.knownBytes)}</p>
        <DraftSpaceEstimate estimate={snapshot.draftSpace}/>
        {storageHints && <p>Currently available: primary shared storage {bytesLabel(storageHints.primaryAvailable)} · app storage {bytesLabel(storageHints.privateAvailable)}. These may share space, can change, and do not account for app quotas.</p>}
        <details className="review-details"><summary>Photo-by-photo details · {filteredReviewFiles.length} of {snapshot.files.length}</summary><p>Known source size: {snapshot.knownBytes === null ? 'too large to total' : `${snapshot.knownBytes} bytes`}{snapshot.unknownSizes ? ` · ${snapshot.unknownSizes} size(s) unknown` : ''}. Size and modification time can reveal changes, but matching values do not prove a file is unchanged.</p><div className="form"><label>Show photos<select value={reviewFilter} onChange={e => { setReviewPage(0); setReviewFilter(e.target.value); }}><option value="all">All photos</option><option value="assigned">Assigned</option><option value="unassigned">Unassigned</option><option value="missing-time">Missing capture time</option><option value="existing-gps">Readable EXIF GPS</option><option value="raw-companion">Possible ORF companion</option><option value="rename-collision">Filename collisions</option><option value="exif-description">EXIF description reported</option><option value="xmp-description">XMP description reported</option></select></label></div><p>{filteredReviewFiles.length} of {snapshot.files.length} match this filter</p><PageControls page={currentReviewPage} count={filteredReviewFiles.length} size={REVIEW_PAGE_SIZE} onChange={setReviewPage} label="Review pages"/><ul className="sessions">{visibleReviewFiles.map(file => <li key={file.source.uri}><div><strong>{file.source.name}</strong><span>Size: {file.source.size >= 0 ? `${file.source.size} bytes` : 'unknown'} · {file.companion}{file.companionName && ` (${file.companionName})`}</span><span>Camera: {[file.cameraMake, file.cameraModel].filter(Boolean).join(' ') || 'unknown'} · dimensions reported by metadata: {file.imageWidth && file.imageHeight ? `${file.imageWidth} × ${file.imageHeight}` : 'unknown'}</span><span>Source check: {rechecks[file.source.uri] || 'not checked'}</span><span>Current capture time: {file.currentTime || 'unknown'}{file.currentSubseconds ? `.${file.currentSubseconds}` : ''}</span><span>EXIF digitized time: {file.digitizedTime || 'unknown'} · EXIF modification time: {file.metadataModifiedTime || 'unknown'}</span><span>Reviewed original time: {file.originalTime || 'not supplied'} · {file.baselineSource}</span><span>Embedded baseline: {file.reportedBaseline || 'not available'}{file.reportedSubseconds ? `.${file.reportedSubseconds}` : ''} · original offset: {file.reportedOriginalOffset || 'unknown'} · {file.provenance}</span><span>Embedded original filename: {file.reportedOriginalFileName || 'unknown'} · first job: {file.reportedInitialJobId || 'unknown'} · latest job: {file.reportedLastAppliedJobId || 'unknown'}</span><span>Embedded latest timezone: {file.reportedLastAppliedZone || 'unknown'} · offset: {file.reportedLastAppliedOffset || 'unknown'} · review required</span><span>Estimate: {file.estimatedTime || 'unknown'} · baseline unverified</span><span>Assignment: {file.assignment || 'Unassigned'}</span><span>EXIF GPS: {gpsLabel(file.currentGps)} · {file.gpsAction === 'replace' ? `Replace with ${gpsLabel(file.proposedGps)}` : 'Keep existing'}</span><span>EXIF description: {file.exifDescriptionState === 'reported' ? file.exifDescription || '(empty)' : file.exifDescriptionState}</span><span>XMP x-default in readable packet: {file.xmpDescriptionState === 'reported' ? file.xmpDescription || '(empty)' : file.xmpDescriptionState}{file.xmpDescriptionAlternatives ? ` · ${file.xmpDescriptionAlternatives} language(s)` : ''}</span><span>Other XMP and IPTC descriptions are not fully checked</span><span>Session description: {file.status === 'unassigned' ? 'unchanged' : file.proposedDescription || 'none'}</span><span>Site timezone: {file.siteZone || 'not set'}{file.siteZone ? file.siteZoneConfirmed ? ' · confirmed' : ' · needs confirmation' : ''}</span><span>EXIF offset: {file.currentOffset || 'unknown'} → {file.offsetAction === 'keep' ? 'keep' : file.proposedOffset || 'unresolved'}</span>{renameEnabled && file.status !== 'unassigned' && <span>Filename estimate: {file.rename}</span>}{mtimeEnabled && file.status !== 'unassigned' && <span>File modification time estimate: {file.mtime}</span>}{file.renameCollisionCount > 0 && <span>Filename candidates already in use or reserved: {file.renameCollisionCount}</span>}{file.warnings.map(warning => <span key={warning}>{warning}</span>)}</div><span className="badge">{file.status === 'unassigned' ? 'Unassigned · unchanged' : 'Needs review'}</span></li>)}</ul></details></>;
    })()}
    {Capacitor.isNativePlatform() && <>
      {draftStorageWarning && <p className="error" role="alert">{draftStorageWarning}</p>}
      {batchReview && (() => {
        const renamePlan = computeBatchRenamePlan(batchReview.items);
        return <section className="reviewed-batch-card" aria-label="Reviewed batch"><h3>Ready to apply · {batchReview.items.length} photo(s)</h3><p>{renamePlan.jpegCount > 0 ? `Will rename ${renamePlan.jpegCount} JPEG(s)${renamePlan.orfCount ? ` + ${renamePlan.orfCount} ORF(s)` : ''} after verified edits. ` : 'Filenames stay the same. '}{mtimeEnabled ? 'File modified times will update where supported. ' : ''}{autoCleanupBackup ? 'Original backups will be removed automatically after each verified edit.' : 'Verified original backups will be kept in this app until removed.'}</p>{batchReview.items.some(item => item.warnings?.length > 0) && <p className="error">{batchReview.items.reduce((total, item) => total + (item.warnings?.length || 0), 0)} metadata warning(s) — expand below to inspect before applying.</p>}<details><summary>Inspect prepared changes · {batchReview.items.length} photo(s)</summary><ul className="sessions">{batchReview.items.map(result => {
          const rPlan = renamePlan.byReviewId[result.reviewId];
          return <li key={result.reviewId}><div><strong>{result.name}</strong><span>{result.batchState === 'COMMITTED' ? 'Already edited and checked' : result.batchState === 'NO_CHANGE' ? 'Already checked · no changes needed' : result.status === 'NO_CHANGE' ? 'No changes needed' : 'Prepared change'} · {result.corrected} · {result.offset}</span>{rPlan && <span>Rename: {rPlan.status === 'planned' ? `${result.name} → ${rPlan.jpeg}${rPlan.raw ? ` (+ ${rPlan.raw})` : ''}` : rPlan.status === 'unchanged' ? 'unchanged (already matches template)' : `skipped (${rPlan.reason})`}</span>}<DraftDetails result={result} renamePlan={rPlan}/>{result.warnings?.map(warning => <span key={warning} className="error">May remove {warning} metadata</span>)}</div></li>;
        })}</ul></details>{writeAvailable ? <><label className="auto-cleanup-toggle"><input type="checkbox" disabled={draftWorking} checked={autoCleanupBackup} onChange={e => toggleAutoCleanupBackup(e.target.checked)}/> Remove original backup automatically after each verified edit (saves storage; cannot restore afterwards)</label><button className="primary review-cta" onClick={applyReviewedBatch} disabled={draftWorking || (renameEnabled && selectionMode === 'folder' && !renameTemplateCheck.valid)}>Apply reviewed edits</button></> : <p>{writeUnavailableReason ? `${writeUnavailableReason}.` : 'Apply is unavailable in this build.'}</p>}</section>;
      })()}
      {writeAvailable && !editNotificationsEnabled && <div className="actions"><p>Photo-edit notifications are disabled. Edits can continue in the background; return here to stop them or check progress.</p><button onClick={async () => {
        try {
          const result = await PhotoBrowser.requestEditNotifications();
          setEditNotificationsEnabled(result.notificationsEnabled === true);
          if (!result.notificationsEnabled) setDraftMessage('Notifications remain disabled. You can enable them in Android app settings, or return here for progress and Stop.');
        } catch { setDraftMessage('Could not request notifications. You can enable them in Android app settings.'); }
      }}>Enable edit notifications</button></div>}
      {batchWriting && <div role="status"><p>Finished {batchProgress} of {batchTotal} photo(s).</p><button onClick={stopBatchWrite} disabled={batchStopping}>{batchStopping ? 'Finishing current photo…' : 'Stop after current photo'}</button></div>}
      {draftProgress && !quickStep && <p role="status">{cleaningIncomplete ? 'Removing incomplete draft' : cleaningCompletedBackups ? 'Checking & removing backup' : checkingAllDrafts ? 'Checking draft' : 'Preparing photo'} {draftProgress.current} of {draftProgress.total}…</p>}
      {draftMessage && <p role="status">{draftMessage}</p>}
      {batchResult && <section aria-label="Batch results"><h3>Batch results</h3>{batchResult.uncertain && <p>Some photos may have been edited. Check their write records below before trying again.</p>}{batchResult.preflightStop && <p>{preflightStopText(batchResult.reviewed.some(item => item.batchState === 'COMMITTED'))}</p>}<ul className="sessions">{batchResult.reviewed.map(item => {
        const outcome = batchResult.items.find(entry => entry.reviewId === item.reviewId);
        const labels = {
          COMMITTED: outcome?.backupRemoved ? 'Edited and checked · backup removed' : 'Edited and checked · backup retained',
          ALREADY_COMMITTED: outcome?.backupRemoved ? 'Previously edited and checked · backup removed' : 'Previously edited and checked · backup retained',
          NO_CHANGE: 'No changes needed',
          NEEDS_REVIEW: 'Needs review before editing',
          NEEDS_RECOVERY: 'Check write record and restore if needed',
        };
        const stoppedHere = batchResult.preflightStop?.reviewId === item.reviewId;
        const reason = stoppedHere ? batchAttemptReasonText(batchResult.preflightStop.reason)
          : outcome?.status === 'NEEDS_REVIEW' || outcome?.status === 'NEEDS_RECOVERY' ? batchAttemptReasonText(outcome.reason) : '';
        const previouslyCompleted = batchResult.preflightStop && item.batchState === 'COMMITTED' ? 'Previously edited and checked' :
          batchResult.preflightStop && item.batchState === 'NO_CHANGE' ? 'Previously checked · no changes needed' : '';
        const label = outcome ? labels[outcome.status] || 'Check write record' : batchResult.uncertain ? 'Status unknown · check write record'
          : previouslyCompleted || (stoppedHere ? 'Needs review' : 'Not processed');
        const renamed = renameResult?.items?.find(entry => entry.reviewId === item.reviewId || entry.originalJpegName === item.name);
        const mtimeLabel = outcome?.mtime === 'UPDATED' ? 'File modified time updated and verified' : outcome?.mtime === 'UNCHANGED' ? 'File modified time already matched' : outcome?.mtime === 'UNAVAILABLE' ? 'File modified time could not be verified; inspect the file before retrying' : '';
        return <li key={item.reviewId}><div><strong>{item.name}</strong><span>{label}</span>{reason && <span>{reason}</span>}{mtimeLabel && <span>{mtimeLabel}</span>}{outcome?.gallery && <span>{outcome.gallery === 'SCANNED' ? 'Gallery scan completed' : 'Gallery refresh could not be confirmed · it may show old details'}</span>}{renamed && <span>{renamed.reverted ? `Reverted to ${renamed.originalJpegName}${renamed.originalOrfName ? ` (+ ${renamed.originalOrfName})` : ''}` : renamed.status === 'RENAMED' ? `Renamed to ${renamed.actualJpegName}${renamed.actualOrfName ? ` (+ ${renamed.actualOrfName})` : ''}` : renamed.status === 'UNCHANGED' ? 'Filename unchanged' : `Rename: ${renamed.reason || renamed.status}`}</span>}</div></li>;
      })}</ul>{((renameResult && renameResult.status !== 'NO_CHANGES' && renameResult.status !== 'REVERTED') || (rescanRequired.size > 0 && (canRescanFolder || canRescanPhotos))) && <div className="actions">{rescanRequired.size > 0 && (canRescanFolder || canRescanPhotos) && <button type="button" className="primary" disabled={scanning || updatingAccess || draftWorking} onClick={() => canRescanFolder ? resumeFolder() : resumePhotos()}>{canRescanFolder ? 'Rescan folder now' : 'Rescan photos now'}</button>}{renameResult && renameResult.status !== 'NO_CHANGES' && renameResult.status !== 'REVERTED' && <button type="button" disabled={draftWorking} onClick={() => revertRenames(renameResult.renameId)}>Revert renames from this batch</button>}</div>}</section>}
      {snapshot && draftOutcomeFiles.length > 0 && (() => {
        const hasTzError = draftOutcomeFiles.some(file => /site timezone|repeated time/i.test(draftOutcomes[file.source.uri]?.error || ''));
        const hasMissingExifError = !allowMissingExif && draftOutcomeFiles.some(file => /original capture time|Original capture tag is missing/i.test(draftOutcomes[file.source.uri]?.error || ''));
        const hasAmbiguous = snapshot.files.some(file => file.zoneStatus === 'ambiguous' && file.zoneCandidates?.length > 0 && file.offsetAction === 'unresolved');
        const failedOutcomes = draftOutcomeFiles.filter(file => draftOutcomes[file.source.uri]?.error);
        return <>{(hasTzError || hasMissingExifError) && <div className="issue-box" role="region" aria-label="Quick fixes for draft errors">
          <strong>Quick fixes</strong>
          <div className="actions">
            {hasTzError && deviceZone && <button type="button" disabled={draftWorking} onClick={applyDeviceTimezoneNow}>Use device timezone ({deviceZone})</button>}
            {hasTzError && hasAmbiguous && <button type="button" disabled={draftWorking} onClick={useEarlierOffsetForAllAmbiguous}>Use earlier offset for repeated times</button>}
            {hasMissingExifError && <button type="button" disabled={draftWorking} onClick={() => toggleAllowMissingExif(true)}>Allow missing EXIF &amp; refresh preview</button>}
          </div>
        </div>}<details className="review-details" open={failedOutcomes.length > 0}><summary>Prepared draft results · {draftOutcomeFiles.length}{failedOutcomes.length ? ` (${failedOutcomes.length} need review)` : ''}</summary><PagedRows items={draftOutcomeFiles} label="Prepared draft results" render={file => {
          const outcome = draftOutcomes[file.source.uri], result = outcome.result;
          return <li key={file.source.uri}><div><strong>{file.source.name}</strong>
            {outcome.error ? <span className="error">{outcome.error}</span> : <><span>{result.status === 'NO_CHANGE' ? 'No changes needed' : 'Draft prepared'} · {result.corrected} · {result.offset}</span>
              <DraftDetails result={result}/>
              {result.warnings?.map(warning => <span key={warning} className="error">May remove {warning} metadata</span>)}</>}
          </div></li>;
        }}/></details></>;
      })()}
    </>}</section>
    {snapshot && <section className="panel"><details className="advanced-options"><summary>Original photo access · {Object.keys(originalChecks).length > 0 ? `${Object.values(originalChecks).filter(v => v.state === 'original bytes fingerprinted').length} of ${snapshot.files.length} checked` : 'not checked yet'}</summary><h2>Original photo access</h2><p>Android may ask for access to photos and their location metadata. The check reads and fingerprints the original bytes of each photo in this review; it can take time, and does not change photos or refresh the EXIF GPS shown above. You can recheck fingerprints during this review to spot content changes. A match describes the bytes at the time of recheck; it is not a backup or permission to edit.</p><div className="actions"><button onClick={() => checkOriginals('initial')} disabled={checkingOriginal || rescanRequired.size > 0}>{checkingOriginal ? 'Checking original access…' : 'Check original photo access'}</button>{!checkingOriginal && Object.values(originalChecks).some(value => value.sha256) && <button onClick={() => checkOriginals('compare')} disabled={rescanRequired.size > 0}>Recheck fingerprints</button>}{checkingOriginal && <button onClick={cancelOriginals} disabled={cancellingOriginal}>{cancellingOriginal ? 'Stopping…' : 'Cancel check'}</button>}</div>{checkingOriginal && originalProgress && <p role="status">Checking photo {originalProgress.current} of {originalProgress.total}…</p>}{Object.keys(originalChecks).length > 0 && <PagedRows items={snapshot.files} label="Original photo access" render={file => <li key={file.source.uri}><div><strong>{file.source.name}</strong><span>{originalAccessLabel(originalChecks[file.source.uri]?.state)}</span>{originalComparisons[file.source.uri] && <span className={originalComparisons[file.source.uri] === 'matched' ? '' : 'error'}>{originalComparisonLabel(originalComparisons[file.source.uri])}</span>}{originalChecks[file.source.uri]?.sha256 && <details><summary>Initial SHA-256 fingerprint</summary><code className="hash-value">{originalChecks[file.source.uri].sha256}</code></details>}</div></li>}/>}</details></section>}
    {Capacitor.isNativePlatform() && <section className="panel">
      <details className="advanced-options"><summary>Saved drafts, backups &amp; manual controls · {draftItems.length} item(s){draftItems.length > 0 ? ` · ${bytesLabel(sumKnownBytes(draftItems, 'bytes'))}` : ''}</summary>
      <h2>Private draft previews</h2>
      <p>Prepare copies manually, inspect or remove saved backups, check write records to restore originals, or reopen saved batches.</p>
      <div className="actions">
        <button onClick={prepareDrafts} disabled={!snapshot || draftWorking || checkingOriginal || rescanRequired.size > 0}>Prepare drafts for assigned photos</button>
        {draftWorking && draftProgress && !checkingAllDrafts && !cleaningIncomplete && !quickStep && <button onClick={cancelDrafts}>Stop preparing</button>}
        <button onClick={refreshSavedDrafts} disabled={draftWorking}>Refresh saved drafts</button>
        <button onClick={reviewPreparedBatch} disabled={draftWorking || batchSelection.length === 0 || batchSelection.length > 256}>Review selected drafts</button>
        <button onClick={loadBatchHistory} disabled={draftWorking}>Check saved batches</button>
        <button onClick={loadRenameHistory} disabled={draftWorking}>Check rename history</button>
      </div>
      {batchSelection.length > 256 && <p className="error">Choose no more than 256 drafts at a time.</p>}
      {draftItems.length > 0 && <><p>Known private draft files: {bytesLabel(sumKnownBytes(draftItems, 'bytes'))} · Original backup files: {bytesLabel(sumKnownBytes(draftItems.filter(item => item.hasBackupFile), 'backupBytes'))}. These are file sizes, not all app storage; an inventory does not verify that a backup can be restored.</p><p>Backups stay in the app until you remove them. Removing the app also removes its backups.</p>{(incompleteDrafts.length > 0 || completedBackupCandidates.length > 0 || checkableDrafts.length > 1 || checkedDraftIds.length > 0) && <div className="actions" aria-label="Batch draft selection">{incompleteDrafts.length > 0 && <button type="button" disabled={draftWorking} onClick={removeIncompleteDrafts}>Remove incomplete preparations ({incompleteDrafts.length})</button>}{completedBackupCandidates.length > 0 && <button type="button" disabled={draftWorking} onClick={removeCompletedBackups}>Remove backups for completed edits ({completedBackupCandidates.length})</button>}{(cleaningIncomplete || cleaningCompletedBackups) && draftProgress && <button type="button" onClick={cancelDrafts}>Stop cleanup</button>}{checkableDrafts.length > 1 && <button type="button" disabled={draftWorking} onClick={checkAllSavedDrafts}>Check all saved drafts ({checkableDrafts.length})</button>}{checkingAllDrafts && draftProgress && <button type="button" onClick={cancelDrafts}>Stop checking</button>}{checkedDraftIds.length > 0 && <button type="button" disabled={draftWorking || checkedDraftIds.slice(0, 256).every(id => batchSelection.includes(id))} onClick={() => { setBatchReview(null); setBatchSelection(checkedDraftIds.slice(0, 256)); }}>{checkedDraftIds.length > 256 ? 'Select first 256 checked' : `Select all checked (${checkedDraftIds.length})`}</button>}{batchSelection.length > 0 && <button type="button" disabled={draftWorking} onClick={() => { setBatchReview(null); setBatchSelection([]); }}>Clear selection ({batchSelection.length})</button>}</div>}<PagedRows items={draftItems} label="Saved private drafts" render={item => {
        const checked = draftReopened[item.reviewId];
        return <li key={item.reviewId}><div><strong>{item.name || `Draft ${item.reviewId.slice(0, 8)}`}</strong>
          <span>{bytesLabel(item.bytes)} in known private files · {item.journalEvidence ? 'Write record · check status' : item.suspicious ? 'Needs review' : item.hasReview ? 'Saved draft' : 'Incomplete preparation'}</span>
          <span>{item.hasBackupFile ? `Original backup file: ${bytesLabel(item.backupBytes)}` : 'No backup file in this inventory'}</span>
          {checked?.error && <span className="error">{checked.error}</span>}
          {checked?.recovery && <><span>Write record: {({ PREPARED: 'Prepared; no write recorded', WRITE_STARTED: 'Write interrupted', OUTPUT_VERIFIED: 'Edited photo checked; completion interrupted', COMMITTED: 'Edit completed', RESTORE_STARTED: 'Restore interrupted', RESTORED: 'Original restored', ABORTED: 'Unstarted write closed', CLEANUP_STARTED: 'Backup cleanup interrupted', CLEANED: 'Backup removed; record retained', COMMITTED_CLEANUP_STARTED: 'Edited photo · backup cleanup interrupted', COMMITTED_CLEANED: 'Edited photo · backup removed; record retained' })[checked.recovery.state] || 'Needs review'}</span><span>Current photo: {bytesLabel(checked.recovery.size)} · checked for recovery</span></>}
          {checked?.result && <><span>Original and private copies checked · {checked.result.corrected} · {checked.result.offset}</span>
            <label className="check"><input type="checkbox" disabled={draftWorking} checked={batchSelection.includes(item.reviewId)} onChange={e => { setBatchReview(null); setBatchSelection(old => e.target.checked ? [...old, item.reviewId] : old.filter(id => id !== item.reviewId)); }}/> Include in batch review</label>
            <DraftDetails result={checked.result}/>
            {checked.result.warnings?.map(warning => <span key={warning} className="error">May remove {warning} metadata</span>)}</>}
        </div><div className="actions">
          {!item.journalEvidence && item.hasReview && item.uri && <button disabled={draftWorking} onClick={() => manageDraft(item, 'check')}>Check again</button>}
          {!item.journalEvidence && <button disabled={draftWorking} onClick={() => manageDraft(item, 'remove')}>Remove private copies</button>}
          {['RESTORED', 'ABORTED', 'CLEANUP_STARTED'].includes(checked?.recovery?.state) && <button disabled={draftWorking} onClick={() => finishRecovery(item, checked.recovery, 'cleanup')}>{checked.recovery.state === 'CLEANUP_STARTED' ? 'Finish removing backup' : 'Remove private backup'}</button>}
          {['COMMITTED', 'COMMITTED_CLEANUP_STARTED'].includes(checked?.recovery?.state) && <button disabled={draftWorking} onClick={() => finishRecovery(item, checked.recovery, 'cleanup-committed')}>{checked.recovery.state === 'COMMITTED_CLEANUP_STARTED' ? 'Finish removing original backup' : 'Remove original backup'}</button>}
          {item.journalEvidence && item.hasReview && item.uri && <button disabled={draftWorking} onClick={() => manageDraft(item, 'inspect-recovery')}>Check write record</button>}
          {['COMMITTED', 'COMMITTED_CLEANED', 'RESTORED'].includes(checked?.recovery?.state) && <button disabled={draftWorking} onClick={() => refreshWriteGallery(item, checked.recovery)}>Refresh gallery</button>}
          {checked?.recovery?.state === 'PREPARED' && <button disabled={draftWorking} onClick={() => finishRecovery(item, checked.recovery, 'abort')}>Close unstarted write</button>}
          {['WRITE_STARTED', 'OUTPUT_VERIFIED', 'COMMITTED', 'RESTORE_STARTED'].includes(checked?.recovery?.state) && <button disabled={draftWorking} onClick={() => finishRecovery(item, checked.recovery, 'restore')}>Restore original backup</button>}
        </div></li>;
      }}/></>}</details>
      {batchHistory && <section aria-label="Saved batches"><h3>Saved batches</h3><p>These records describe what happened at the time. Photos may have changed since then. Check a photo's write record below to restore its backup.</p><p>Exported reports include filenames, planned capture times, locations, descriptions and photo fingerprints. They are not a full original metadata inventory.</p>{batchHistory.length === 0 ? <p>No confirmed batches found.</p> : batchHistory.map(batch => <details key={batch.batchId}><summary>Batch {batch.batchId.slice(0, 8)} · {batch.available ? `${batch.photos.length} photo(s)` : 'needs review'}</summary>{!batch.available ? <p>Could not read this batch. Check saved drafts and keep any backups.</p> : <>{timestampEvidenceWarning({ timestampEvidenceStatus: batch.timestampEvidenceStatus }) && <p role="alert">{timestampEvidenceWarning({ timestampEvidenceStatus: batch.timestampEvidenceStatus })} Batch results need review.</p>}<button disabled={draftWorking} onClick={() => exportSavedBatch(batch)}>Export batch report</button>{batch.attemptReviewId && <p>{batch.attemptPhase === 'PREFLIGHT' ? 'Last check stopped on' : 'Last photo being processed'}: {batch.photos.find(photo => photo.reviewId === batch.attemptReviewId)?.name || 'photo unavailable'}. Check its status below.</p>}
        {batch.attemptRecordStatus === 'UNAVAILABLE' && <p role="alert">{describeSavedAttempt(batch)}</p>}
        {batch.attemptState && !batch.attemptRecordStatus && !batch.timestampEvidenceStatus && <p>{describeSavedAttempt(batch)}</p>}
        {writeAvailable && canReviewSavedBatch(batch) && <button disabled={draftWorking} onClick={() => reopenBatchReview(batch)}>Review remaining edits</button>}
        <ul className="sessions">{batch.photos.map(photo => {
        const labels = { PENDING: 'No completed edit recorded', NO_CHANGE: 'No changes were needed', COMMITTED: 'Edited and checked', COMMITTED_RESULT_MISSING: 'Edit checked · result record incomplete', NEEDS_RECOVERY: 'Check write record and restore if needed', RESTORED: 'Original restored', ABORTED: 'Unstarted write closed', CLEANUP_INTERRUPTED: 'Backup removal interrupted', CLEANED: 'Backup removed', EDITED_CLEANUP_INTERRUPTED: 'Edited photo · backup removal interrupted', EDITED_BACKUP_REMOVED: 'Edited photo · backup removed', NEEDS_REVIEW: 'Record needs review' };
        const mtimeLabels = { REQUESTED: 'Modification-time update requested; no attempt recorded', STARTED: 'Modification-time update interrupted or outcome unknown', UPDATED: 'Modification time updated and checked', UNCHANGED: 'Modification time already matched', UNVERIFIED: 'Modification-time result could not be verified' };
        return <li key={photo.reviewId}><div><strong>{photo.name || `Photo ${photo.reviewId.slice(0, 8)}`}</strong><span>{labels[photo.state] || 'Record needs review'}</span>{photo.mtimeStatus && <span>{mtimeLabels[photo.mtimeStatus] || 'Modification-time result needs review'}</span>}</div></li>;
      })}</ul></>}</details>)}</section>}
      {renameHistory && <section aria-label="Rename history"><h3>Rename history</h3>{renameHistory.length === 0 ? <p>No rename batches recorded yet.</p> : renameHistory.map(record => {
        const renamedCount = (record.items || []).filter(item => item.status === 'RENAMED' || item.status === 'AUTO_SUFFIXED' || item.status === 'ORF_AUTO_SUFFIXED' || item.status === 'JPEG_ONLY_ORF_FAILED').length;
        const canRevert = record.status !== 'REVERTED' && (renamedCount > 0 || (record.items || []).some(item => item.status?.endsWith('_PENDING') || item.status === 'JPEG_RENAMED'));
        return <details key={record.renameId}><summary>Rename {record.renameId.slice(0, 8)} · {renamedCount} file(s) · {record.status === 'REVERTED' ? 'Reverted' : record.status === 'PARTIAL_REVERT' ? 'Partially reverted' : record.status === 'IN_PROGRESS' ? 'Interrupted or in progress · inspect folder' : 'Applied'}</summary>
          {canRevert && writeAvailable && <div className="actions"><button type="button" disabled={draftWorking} onClick={() => revertRenames(record.renameId)}>Revert renames</button></div>}
          <ul className="sessions">{(record.items || []).map((item, idx) => <li key={`${record.renameId}-${idx}`}><div><strong>{item.originalJpegName}</strong><span>{item.reverted ? `Reverted back to ${item.originalJpegName}` : item.actualJpegName ? `→ ${item.actualJpegName}${item.actualOrfName ? ` (+ ${item.actualOrfName})` : ''}` : item.status}{item.reason ? ` · ${item.reason}` : ''}{item.revertNote ? ` · ${item.revertNote}` : ''}</span></div></li>)}</ul>
        </details>;
      })}</section>}
    </section>}
  </main>;
}
createRoot(document.getElementById('root')).render(<App/>);
