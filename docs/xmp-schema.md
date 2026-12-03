# Test provenance schema v1

Namespace URI: `https://fishese.cc/ns/photo-metadata-editor/1.0/`. The suggested prefix is `pme`; readers must match the URI rather than the prefix. This URI is fixed by the build brief. The schema is being tested and is not yet approved for production writes.

| Property | Meaning |
| --- | --- |
| `provenanceVersion` | Schema version, `1`. |
| `originalCaptureTime` | Initial EXIF camera wall-clock timestamp, without conversion to UTC. Preserve subsecond and original offset representation separately when known. |
| `originalCaptureTimeStatus` | `present` or `missing`; missing must not be replaced by a guessed timestamp. |
| `originalFileName` | The first filename including extension. |
| `initialJobId` | ID of the first successful edit. |
| `lastAppliedJobId` | ID of the most recent successful edit; a no-op does not update it. |
| `originalSubseconds` | Optional initial EXIF subsecond representation, preserved without inventing precision. |
| `originalOffsetTime` | Optional initial EXIF offset representation; it is not confirmation of the corrected capture location. |
| `originalOffsetTimeStatus` | Experimental `present`/`missing` marker distinguishing an originally absent offset from lost provenance. |
| `originalSubsecondsStatus` | Experimental `present`/`missing` marker distinguishing originally absent subseconds from lost provenance. |
| `lastAppliedZone` | Experimental timezone identifier used for the most recent offset calculation. |
| `lastAppliedOffsetTime` | Experimental offset written for the most recent corrected capture time. |
| `lastAppliedCaptureTime` | Experimental last written capture wall time. A future redo must compare it with the current EXIF capture time before replanning from the original baseline. |

Standard `xmpMM:PreservedFileName` is independent of these properties. An existing value must be retained. Incomplete, contradictory, unknown-version or stripped provenance is a review condition, never an automatic baseline. These fields do not replace verified backups or a journal.

The Android experiments exercise the namespace and experimental status and timezone fields on synthetic copies, including absent original offset/subseconds, DST gaps and overlaps, non-compounding reruns and conflicting provenance. The main app's private first-edit draft writes and verifies the experimental last-applied capture time; its private rerun path requires and validates it before use. Older provenance without this field remains available for review. The expanded fields have not been approved for production. Missing capture baselines, legacy TIFF XMP, and broader conflicting or duplicate representations remain outside the production gate.
