# Proposed timestamp transaction experiment — 2026-11-26

Status: design and executable transition model only. Not integrated or approved for shared-photo mutation. Source: current `SafePhotoWriter`, `PhotoWriteRecovery`, `EditJournalStore`, `MutablePhotoSource`, `JpegModificationTime`, and successful synthetic full-adapter capability test reported by the coordinating agent. No phone claim.

**Implementation update, 2026-11-28:** An opt-in coordinator now models one live byte-and-time transaction using only an injected synthetic backend. It pins the common and photo guards, ties restore permission to a receipt successfully published in that live session, and has emulator tests for failed publication, lost intent evidence, guard loss and exact nanosecond ordering. The only backend is an app-private test fixture that simulates times in Java. No real source adapter, backup-durability guarantee, restart recovery or user-facing integration is provided; this remains an experiment.

## Current constraints verified in source

- `SafePhotoWriter` journals PREPARED / WRITE_STARTED / OUTPUT_VERIFIED / COMMITTED and verifies staged bytes, but captures no exact original filesystem mtime. Rewriting bytes normally changes mtime before any planned timestamp operation.
- `PhotoWriteRecovery` restores and syncs original bytes, then records RESTORED. It neither captures nor restores the original mtime.
- `EditJournalStore` version 1 uses fixed-size checksummed chained records, file force, atomic move and reread. Operation-aware publication now also fsyncs the held journal directory, and later effectful consumers re-sync surviving entries before use. Backup data, record and checkpoint creation sync their immediate checked directories. These barriers cannot reconstruct lost legacy records; ancestor provisioning and full power-loss durability remain unresolved.
- `MutablePhotoSource.UpdateSession` exposes byte operations but no file identity, stat, or trusted timestamp operation. Do not add a general descriptor getter.
- `JpegModificationTime` accepts a millisecond capture-time target and cannot exactly restore an original mtime containing submillisecond nanoseconds. Do not round the saved original.
- `JpegMtimeCapability.check` closes every descriptor and returns no capability. Its success expires at return and never authorizes a subsequent setter.

## Isolation and rollout boundary

Implement any future experiment as a separate version-2 transaction writer and recovery component. Require **both** BuildConfig.WRITE_ACCEPTANCE and BuildConfig.MTIME_PROTOTYPE, debug build, API >= 31, explicit reviewed timestamp selection, and exact currently authorized primary MediaStore item. Check the gate at coordinator, adapter entry, recovery entry, and native mutation entry. Do not connect this experiment to bridge, service, UI, ordinary writer, batch outcomes, or committed history yet. An injected backend may model effects only in tests; normal builds must reject before opening a provider `rw` descriptor or creating a source-operation intent.

Keep the native target under the existing opt-in Gradle conditional. The ordinary byte-only writer and v1 journal retain their existing semantics. Never reinterpret a legacy COMMITTED or RESTORED record as evidence about filesystem time. Legacy plans lack exact original nanoseconds and cannot opt into timestamp restore after the fact.

Before any integration, every inventory, cleanup, batch resume, committed-history, report and recovery reader must understand or quarantine the v2 evidence. Otherwise an older byte-only cleanup could discard the only original timestamp. Use a versioned journal in the existing recognized evidence namespace: legacy readers reject it, rather than silently treating an unknown sidecar as absent. Do not change enum ordinals or reinterpret v1 records. A new confirmed review fingerprint must include timestamp policy and target.

## Immutable transaction envelope

Capture before the first source-byte or timestamp mutation, while exact direct-read, requireOriginal-read and genuine provider-O_RDWR descriptors remain held and have independently verified stable bytes:

- transaction/review IDs and review fingerprint; canonical primary MediaStore URI and row ID; canonical reviewed DATA path/name and primary volume;
- full untruncated device/inode, regular-file type and single-link count; original size and SHA-256; original mtime **seconds plus 0..999999999 nanoseconds**, and ctime seconds/nanoseconds;
- requested target seconds/nanoseconds derived from confirmed CaptureTimePlan; staged byte size/hash; verified-backup checkpoint identity/hash;
- boot/session and mount-view evidence adequate to reject reboot/remount ambiguity. Do not treat a mount ID, URI, filename, digest, or inode alone as durable identity. If trusted boot/mount evidence is unavailable, disable automatic restart recovery rather than inventing it.

Require both original and target exact timestamps to be representable by the experimental native backend before recording PREPARED or touching bytes. Initially restrict seconds to the existing signed-32-bit nonnegative range, while preserving all original nanoseconds. Reject unsupported original times before byte writes. Store no grants, passwords, descriptors, or purported reusable capabilities.

## Durable transitions and source operations

Each append: create a new bounded NOFOLLOW record without replacement; write complete encoded record and checksum; force file; publish atomically without replacement; **fsync the app-private journal directory**; reread and verify chain/envelope/state. An unavailable/failed file or directory sync is failure, even if the bytes can be reread. Keep partial/colliding evidence; never replace or silently repair it. Serialize with the existing operation lock plus per-photo lock. Durable filesystem guarantees remain scoped to the tested implementation; they do not prove real power-loss behavior or withstand deletion of all trailing evidence.

Combined state order:

1. PREPARED contains exact original mtime and baseline identity before bytes change.
2. BYTE_ATTEMPT is durable before truncation. Write/flush/fsync staged bytes through the still-held verified provider session; full readback and stable identity -> BYTES_VERIFIED receipt containing current mtime/ctime.
3. MTIME_ATTEMPT is durable before timestamp syscall. Reverify exact same held descriptor against the BYTES_VERIFIED receipt, bytes/hash, current row/path/permissions and regular-single-link policy immediately before calling native code. Native must recheck expected full identity, size, exact mtime and ctime, access mode and supported filesystem before futimens; use UTIME_OMIT for atime. Eligibility is an experimental hypothesis, not a syscall-permission guarantee.
4. Sync and independently read back target mtime, bytes, stable identity and current row/path; durable OUTPUT_VERIFIED records the resulting exact mtime/ctime receipt. Only then COMMITTED. A byte-only successful write cannot produce a combined COMMITTED outcome.

The current read-only adapter must not be called and then followed by reopening for mutation. A future separate operation-scoped adapter must own all handles across validation, durable intent, revalidation, syscall, flush and independent readback. It must expose no handle/token that escapes its callback. The native exact-time setter is a new isolated API; do not weaken or silently repurpose the millisecond-only prototype. Hash/stat/identity checks reduce races but cannot exclude an uncooperative concurrent writer; concurrent modifications fail closed whenever observed, and stronger exclusion remains a release gate.

If cancellation occurs before durable intent, no source operation occurs. Once intent exists, cancellation/error/EPERM/native error/fsync failure/readback failure/receipt-write failure leaves an unresolved attempt. Never infer unchanged state from an exception or retry a setter automatically. A result equal to the target still needs synced readback and a durable receipt. This experiment must not promise restoration of ctime; setting mtime necessarily changes ctime.

## Recovery and restore ordering

Inspect read-only first. Bind recovery confirmation to a fresh observation and journal version/head. Reopen/revalidate in a new pinned session; never reuse an earlier capability result. Reject changed URI/path, wrong mount/boot, different full device/inode, alias/link, unstable time, hash or size, revoked permission, corrupted/partial journal, or missing trusted backup.

- PREPARED with the complete exact original baseline still present can close as ABORTED after fresh confirmation; any disagreement stays unresolved.
- An attempt record without a durable corresponding post-operation receipt is **ambiguous**. Seeing matching bytes or even target mtime is not proof the attempted syscall caused that state. Changed ctime cannot be attributed to this app after a crash. Classify NEEDS_REVIEW; do not automatically resume, restore time or byte-truncate it. A deliberate future identity-rebinding workflow would require its own explicit review/design and is not part of this proposal.
- A stable durable receipt can support a newly confirmed restoration only when fresh full evidence exactly matches that receipt in the trusted same boot/mount context. Different content or ctime, even at the same path/inode, requires review. This conservatism intentionally leaves some interrupted byte writes without automated restoration in the timestamp experiment.
- RESTORE_BYTES_ATTEMPT must precede any backup-byte rewrite. Restore, flush and independently verify the original full backup bytes first; append RESTORE_BYTES_VERIFIED with fresh mtime/ctime receipt. If bytes already match, still sync, independently read and record their current stable receipt.
- RESTORE_MTIME_ATTEMPT follows verified original bytes. Revalidate that receipt and set the saved **exact original seconds/nanoseconds**, then flush/read back original bytes and exact mtime. Only a durable RESTORED receipt completes restoration. Never restore time before rewriting bytes, which would immediately change it again.
- An interrupted restore attempt is ambiguous under the same rules. No byte-only RESTORED state or terminal cleanup may claim exact-time restoration. Do not delete original-time records or backup evidence while any combined operation is unresolved.

## Required test layers before connecting mutation

The companion pure Java model exercises transition ordering, file/directory-sync failure, intent ambiguity, exact-nanosecond preservation, receipt identity/ctime/boot mismatches, cancellation, legacy-gate rejection and restore ordering. It performs no source mutations and proves no journal durability or provider behavior.

Next independent tests: bounded v2 parser and checksums; malformed or omitted timestamp fields; chain/head loss, partial records and collisions; file-force/directory-fsync/publication failure injection before every source-effect boundary; exact-time native range/ns validation and unchanged-byte checks on private synthetic fixtures; operation-scoped provider tests with per-photo grants; process death at every intent/syscall/flush/receipt boundary; ordinary/release-build rejection; batch/cleanup/restore compatibility. Only after these may a separate reviewed change connect an opt-in shared-storage transaction. Phone acceptance and actual power-loss/storage-exhaustion tests remain later gates.


# Isolated timestamp journal implementation — 2026-11-26

Status: isolated source and real-file tests; not connected to photo writes. On Android, twelve app-private emulator tests passed, including real directory fsync, directory replacement, corruption and live-guard interruption checks. Later source changes allow verified parent directory aliases and require a receipt to follow an intent published by the same live guard. This supersedes the earlier design's proposed atomic-move publication mechanism only.

`TimestampTransactionJournal.java` persists a bounded v2 immutable envelope and checksummed hash chain. Each transition exclusively creates a retained 32-byte claim, forces it, syncs the held Android directory descriptor, then exclusively creates and forces its bounded record and syncs the directory again. No rename, hard link, replacement or journal-file deletion occurs. Claims and records remain as interruption evidence. The strict reader rejects incomplete pairs, sequence gaps, unexpected ID-prefixed entries, oversized files or text, malformed UTF-8, unsupported versions, checksum/claim/chain mismatches, changed envelopes, invalid transition order, and invalid receipts. A stale reviewed head cannot append.

The immutable envelope stores exact original seconds/nanoseconds and ctime, full device/inode, size/hash and boot/mount evidence, primary item/path/name, reviewed fingerprint, staged size/hash, matching original-backup hash, and target seconds/nanoseconds. It records caller-supplied facts; it does not inspect any source photo or establish that the caller's assertions are true. Its receipts carry full identity, bytes and exact times. Intent states without post-operation receipts are classified uncertain even if current bytes happen to match. Receipt matching never authorizes replay or mutation.

Default Android construction uses NOFOLLOW BasicFileAttributes with a nonnull actual fileKey and captures native lstat device/inode. A guard opens and holds the exact directory descriptor with O_RDONLY|O_NOFOLLOW|O_CLOEXEC|O_NONBLOCK, checks its directory type and full native identity with fstat, and checks pathname and held identity around journal operations. Every publication directory sync calls Android Os.fsync on that held descriptor. There is no NIO read-channel-force fallback. The optional Android failure probe can interrupt/fail before real fsync but cannot replace a successful fsync. File records use actual writable FileChannel.force(true).

`verifyDurable` validates the reviewed complete head, re-forces every observed claim and record, actually fsyncs the held directory, and rereads the same head. Readability alone is not durability. Unsupported metadata identity, native access or fsync blocks the operation. The caller must already have durably provisioned the dedicated app-private directory. These checks detect observable directory replacement; path-based opens still assume cooperating app-private code and are not proof against a hostile concurrent filesystem actor.

Limits: 16 records/32 retained evidence files per transaction ID; 32 KiB per record; 4096 UTF-8 bytes per text field. Exact original/target mtime seconds currently must fit the existing nonnegative signed-32-bit experimental native range. Original nanoseconds are never rounded. Directory replacement, interruption, failed publication or corrupt evidence is retained for review. Losing BOTH files of a trailing transition remains indistinguishable from a valid earlier prefix; one test explicitly demonstrates this limitation. Real power-loss durability is unproven.

Host tests use a clearly explicit directory-sync injection and an actual-metadata adapter; these do not establish Android fsync behavior. On this Windows JDK, BasicFileAttributes.fileKey is always null, so the default constructor correctly rejects the host. The host-only adapter exposes genuine OS volume serial and the full file-index high/low fields through JDK reflection, requiring `-Dsun.nio.fs.ensureAccurateMetadata=true` and `--add-opens=java.base/sun.nio.fs=ALL-UNNAMED`. It forwards actual NOFOLLOW stat attributes and rejects absent/zero identity. It does not substitute path, hash or timestamps for physical identity. No Windows reflection appears in implementation source.

Direct javac compilation against the installed Android 36 API jar and JUnit passed. The real-file host JUnit suite passed 17 tests, including reopening, exact ns, legal combined commit/restore order, corruption with valid recomputed checksums, missing halves/gaps, collision preservation, stale history, bounded parsing, interrupted/failed directory sync, true directory replacement, and the simultaneous trailing-loss limitation. All test fixtures are confined to explicitly created directories and cleaned by exact-root validation. Twelve Android app-private instrumentation tests passed: default publication/reverification, pre-fsync and recovery-fsync failures, directory replacement, alias and symlink handling, live-guard continuity, corrupted or missing evidence, bounded parsing and exact-nanosecond restoration ordering.

Legacy v1 and application integration remain explicit future gates. This store uses a dedicated private directory and its own claim/record namespace. Existing EditJournalStore readers/inventory/backup-cleanup do not know it. It must not be instantiated for a real edit transaction until those readers recognize/quarantine its evidence and bind its envelope to reviewed backup checkpoints. This implementation adds no mutation backend, provider opening, capability token, UI, batch commit, recovery execution or cleanup connection and changes no existing writer gate.

## Isolated backup checkpoints and read-only inspection — 2026-11-29

`TimestampBackupCheckpoint` is opt-in. Under the checked operation and photo guards, it exclusively publishes a backup and checkpoint in the reserved app-private timestamp namespace. Its checkpoint binds the photo-review ID, a digest of the existing canonical journal envelope, the backup size and full SHA-256, and its pinned file identity. It forces the backup and checkpoint and syncs checked directories through the app-data boundary. A returned checkpoint digest can be checked again with fresh guards. Publication or sync failures can leave evidence for review.

The separate opt-in `TimestampTransactionInspector` reads existing journal evidence using operation and photo guards owned by its caller. It leaves the evidence unchanged and provides observations without granting authorization. Partial or unexpected entries and attempts without a matching receipt require review. A reopened receipt records journal evidence only.

The components are still separate. The inspector's current strict namespace checks classify backup/checkpoint siblings as `NEEDS_REVIEW`. The journal does not durably bind the returned checkpoint digest, so a valid checkpoint and a valid journal cannot yet establish a combined recovery record. No real source-byte or timestamp mutations or restart restoration are implemented. Physical power-loss durability and uncooperative writers are unverified.

The target phone passed eight enabled checkpoint tests and six enabled inspector tests, each with one normal-build-only skip in the opt-in variant. The combined journal, coordinator and backup regression ran 39 cases, with 37 passed and two normal-build-only skips. All four normal-build gates passed on the phone and the temporary app was removed. [Test evidence](m0a-status.md)

## Version-3 bound private preparation — 2026-11-29

The opt-in `TimestampTransactionJournal.prepareBound` path pins the checked shared operation, photo and timestamp guards throughout private preparation. It copies the supplied original stream into the reserved private namespace, forces the backup and checkpoint, and completes the checked directory syncs. Only then does it publish version-3 `PREPARED` evidence with the checkpoint SHA-256 returned by backup publication and the photo-review ID from the checked photo lock. The checkpoint continues to bind the canonical envelope and backup contents and identity.

The read-only inspector checks the exact complete bound artifact set, the review lock ID and checkpoint digest, and the pinned backup identity and bytes. Missing or mixed evidence and tampering fail closed. The v2 reader remains supported and retains its original namespace rules. Backup filenames alone cannot give a v2 record a binding. V3 allows only the initial `PREPARED` record. Its readback supplies evidence about private files and cannot provide fresh source observation, a source mutation capability or recovery authority.

The target phone passed seven of eight focused cases, with one normal-build-only skip in the opt-in run. Tests exercised injected sync failures, tampering, directory and lock replacement and mixed or missing evidence. The combined journal, coordinator, backup and inspector regression passed 43 of 46 cases, with three normal-build-only skips. All five normal-build gates passed without skips. The temporary test packages were removed. Readable surviving records do not prove an earlier fsync succeeded. Physical power loss, source/provider effects and durable restoration after restart remain unverified. [Test evidence](m0a-status.md)

## Read-only restart disposition model — 2026-11-29

The v3 parser now recognizes valid receipt chains when every record retains the same backup binding. The production v3 publisher continues to emit only `PREPARED`. Later v3 records used in tests represent modeled histories.

`TimestampRestartRecoveryPlanner` performs no I/O. It requires a previously reviewed head and a distinct fresh inspector observation of the same head with the v3 bound checkpoint. The modeled source must match the envelope's URI, primary root, path and name. It must be a regular single-link file with matching full device and inode, byte count and digest, exact mtime and ctime, and explicitly available matching boot and mount evidence. A valid head and modeled snapshot yield only a candidate disposition. The model provides no authorization to mutate the source or journal. All four intent heads require review, as do v2 evidence and stale, missing or mismatched observations.

If an earlier observation witnessed a later head, comparison can detect a rollback to an earlier prefix. If the trailing claim and record disappear before either observation, matching earlier heads cannot establish that no intent existed. The planner has no real provider backend or source observation and performs no automatic timestamp restore. Physical power-loss behavior remains unverified.

Seven focused tests passed on the target phone without skips. The combined timestamp regression passed 50 of 54 cases, with four ordinary-build-only skips in the opt-in run. All five ordinary-build gates passed and the temporary test apps were removed. [Test evidence](m0a-status.md)
