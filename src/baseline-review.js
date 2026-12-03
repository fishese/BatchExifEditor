import { correctCameraTime, exifWallTime } from './time-and-assignment.js';

// A user-confirmed baseline is a review input, never standalone authorization.
export function confirmBaseline(photo, wallTime, acknowledged) {
  if (!acknowledged) throw new Error('Confirm that this is the original camera time');
  if (!photo?.uri || !Number.isFinite(photo.size) || photo.size < 0 || !Number.isFinite(photo.modified) || photo.modified < 0) throw new Error('Rescan this photo before confirming a baseline');
  const normalized = correctCameraTime(wallTime, 0);
  return Object.freeze({ uri: photo.uri, size: photo.size, modified: photo.modified, wallTime: normalized, source: 'user-confirmed' });
}

export function baselineForPhoto(photo, baseline) {
  if (!baseline || baseline.uri !== photo.uri || baseline.size !== photo.size || baseline.modified !== photo.modified) return null;
  return baseline.wallTime;
}

// Embedded values can guide preview, but native verification is still needed.
export function embeddedBaselineForPhoto(photo) {
  if (photo?.provenance !== 'detected' || typeof photo.embeddedBaseline !== 'string') return null;
  const match = /^(\d{4}:\d{2}:\d{2} \d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?$/.exec(photo.embeddedBaseline);
  if (!match || (match[2] && photo.embeddedSubseconds && match[2] !== photo.embeddedSubseconds)) return null;
  return exifWallTime(match[1], photo.embeddedSubseconds || match[2] || null);
}
