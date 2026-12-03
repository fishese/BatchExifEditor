import { correctCameraTime, exifWallTime, wallTimeNanoseconds } from './time-and-assignment.js';

// Produce only requests that the native draft can independently verify.
export function draftRequest(file, originalCheck, historyResult = null) {
  if (!file || file.status === 'unassigned') throw new Error('Assign the photo before preparing a draft');
  if (originalCheck?.state !== 'original bytes fingerprinted' || !/^[a-f0-9]{64}$/.test(originalCheck.sha256 || ''))
    throw new Error('Check original photo access first');
  if (!file.siteZoneConfirmed || !file.siteZone || !/^[+-]\d{2}:\d{2}$/.test(file.proposedOffset || ''))
    throw new Error('Confirm the site timezone and resolve any repeated time');
  if (!Number.isSafeInteger(file.source?.size) || file.source.size < 2 || !Number.isSafeInteger(file.source?.modified) || file.source.modified < 0)
    throw new Error('Photo size or modification time is unavailable');
  if (typeof file.source?.uri !== 'string' || !file.source.uri.startsWith('content://') || !file.source.name)
    throw new Error('Photo source is unavailable');
  if (file.provenance === 'invalid') throw new Error('Existing edit history needs review');
  if (historyResult?.status === 'possible prior edit — review' || historyResult?.status === 'needs review')
    throw new Error('Possible previous edit needs review before preparing this photo');

  const fromEmbedded = file.provenance === 'detected';
  const rawTime = fromEmbedded ? file.reportedBaseline : file.currentTime;
  const rawSubseconds = fromEmbedded ? file.reportedSubseconds : file.currentSubseconds;
  const match = /^(\d{4}:\d{2}:\d{2} \d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?$/.exec(rawTime || '');
  if (!match || match[2] && rawSubseconds && match[2] !== rawSubseconds) throw new Error('A valid original capture time is required');
  const subseconds = rawSubseconds || match[2] || null;
  const original = exifWallTime(match[1], subseconds);
  const corrected = file.estimatedTime ? correctCameraTime(file.estimatedTime, 0) : null;
  if (!original || !corrected) throw new Error('Capture time needs review');
  if (file.originalTime && correctCameraTime(file.originalTime, 0) !== original)
    throw new Error('The confirmed original time differs from the photo metadata');
  const difference = wallTimeNanoseconds(original) - wallTimeNanoseconds(corrected);
  if (difference % 1_000_000_000n !== 0n) throw new Error('Capture precision differs from the preview');
  const error = Number(difference / 1_000_000_000n);
  if (!Number.isSafeInteger(error)) throw new Error('Camera correction is out of range');
  const offset = file.proposedOffset;
  const offsetMinutes = (Number(offset.slice(1, 3)) * 60 + Number(offset.slice(4, 6))) * (offset[0] === '-' ? -1 : 1);
  if (!['keep', 'replace'].includes(file.gpsAction)) throw new Error('Location action needs review');
  const gps = file.gpsAction === 'replace' ? file.proposedGps : null;
  if (file.gpsAction === 'replace' && (!gps || !Number.isFinite(gps.latitude) || !Number.isFinite(gps.longitude)))
    throw new Error('Location needs review');
  return {
    uri: file.source.uri, name: file.source.name, size: file.source.size, modified: file.source.modified,
    sha256: originalCheck.sha256, original: match[1], subseconds, cameraErrorSeconds: error,
    zone: file.siteZone, zoneConfirmed: true, selectedOffsetMinutes: offsetMinutes,
    expectedCorrected: corrected.slice(0, 19).replace(/^(\d{4})-(\d{2})-(\d{2})T/, '$1:$2:$3 '),
    descriptionAction: file.proposedDescription ? 'replace' : 'keep',
    description: file.proposedDescription || null, gpsAction: file.gpsAction, gps,
  };
}
