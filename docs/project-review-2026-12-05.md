# Project review — 2026-12-05

Reviewed commit `a83bfe3`, focusing on the current internal candidate, original-file safety, the optional rename and modification-time workflows, and the remaining roadmap. This is a targeted review, not a proof of correctness or a full device/provider audit. Findings below are source-based; no physical device or user photos were accessed.

**Follow-up on the review branch, 2026-12-05:** The user chose to keep rename available and accepts the interruption risk. The branch adds pre-operation rename records, per-file fingerprints and partial-revert checkpoints, shared mutation locking, and saved modification-time attempt statuses. Existing rename records without saved fingerprints remain readable but cannot be automatically reverted because their contents cannot be verified; inspect and rename those files manually. Rename execution still depends on the live web view receiving the batch result, so a completed background edit can leave the requested rename unperformed. This remains open. Provider races, interruption and power-loss behavior need device-level validation; fingerprints do not make provider renames atomic or exclude concurrent external changes.

## Findings

### P1 — Rename changes can be lost from recovery history

`SafRenameManager.applyBatch` changes the JPEG and then its ORF before creating and saving a batch record (lines 383–448). Process death, interruption between items, a provider exception after a successful rename but before the name query, or failure to save the final record can leave one or more files renamed without a recoverable record. The exception after a successful JPEG rename is reported as `FAILED` with no actual name, and the equivalent ORF failure is reported as JPEG-only even if the ORF moved. The record writer also does not sync the history directory. This is particularly problematic for a JPEG/ORF pair, where names may no longer match.

The user elected to keep the option available while its recovery is improved, accepting the present interruption risk. Record durable intent before each provider mutation and the returned/observed state after it, with conservative startup recovery for uncertain outcomes. Test process death at each step, post-mutation query failure, and history publication failure on a supported provider. Avoid asserting atomicity across the pair.

### P1 — Revert trusts a name rather than the recorded file identity

`SafRenameManager.revertBatch` locates each item solely by the unique current display name (lines 491–518), then renames the returned URI (lines 521–536). If the original renamed file was moved away and an unrelated file now has that name, confirmation can rename the unrelated file. The stored new URIs are not compared and no content or stable identity evidence is checked. The apply path likewise depends on a folder listing obtained once at the start (lines 313 and 340–361); path-shaped document URIs do not prove the same bytes remain at a name.

Bind both forward and reverse operations to fresh, verifiable source identity and reviewed content, and reject ambiguous or replaced entries. Account for providers that change document URIs on rename; a stored URI or filename alone is insufficient. Test replacing the file at the same name before revert and changing it between preflight and mutation.

### P1 — Partial pair reverts cannot be retried safely

`SafRenameManager.revertBatch` restores the ORF first and then the JPEG, but records only a single `reverted` flag after both succeed (lines 521–549). If ORF succeeds and JPEG fails, the saved record still expects the ORF at its renamed name; the next attempt stops at “Renamed ORF is missing” and never retries the JPEG. An unexpected provider-assigned name after either operation creates a similar unresolved state. A crash before the final record save also loses the partial progress.

Persist and reconcile the two file transitions independently. Test failure, auto-suffix and process death after each half of both forward and reverse operations; preserve explicit uncertain states for manual review.

### P2 — Confirmed renaming depends on the live web view

`applyReviewedBatch` computes rename targets in JavaScript only after the native batch promise returns and invokes `applyFolderRenames` in its `finally` block (`web/main.jsx`, lines 1588–1645). The native foreground service can finish when the web view is recreated or the process is interrupted, but the rename plan is not part of its durable confirmed batch. Consequently the metadata edits can finish without the promised renames, and the saved native batch cannot resume or explain that pending action. Rename also runs under the plugin's `draftLock` rather than the shared native operation guard (`PhotoBrowserPlugin.java`, lines 1150–1181), so the two mutation workflows do not share the same cross-operation fence.

Persist the confirmed optional action and its outcome with the batch and coordinate it with the existing operation guard; report pending, skipped, partial and uncertain outcomes across restart. Test web-view recreation, background completion, cancellation and concurrent recovery or batch activity.

### P2 — Modification-time results are not durable batch outcomes

`ConfirmedBatchService` keeps modification-time results in a local map and attaches them only to the live response (lines 141–173). If the process or web view loses that response, saved batch outcomes do not establish whether the requested timestamp change ran or succeeded. The update itself is best effort and occurs after the edit has committed, so a saved `COMMITTED` status cannot answer that question.

Record the requested option and per-photo attempted, succeeded, unavailable or uncertain result durably, and test interruption around the update and reopening batch history. Do not infer a timestamp result from the metadata edit status.

### P2 — Current guidance and evidence lag the internal build

The previous guide said filenames never change and modification time is never deliberately updated, even though the version-16 handoff and current UI expose both options. The top of the historical plan also says these features remain disabled. Earlier complete target-phone acceptance covered version 2; the newer option paths and current candidate have not thereby gained equivalent end-to-end evidence. The guide and roadmap now distinguish current behavior from historical gates, but the release matrix still needs current-candidate tests. Also verify restore and cleanup after rename: the saved photo recovery checks require the original URI and name (`PhotoWriteRecovery.java`, line 30), while SAF rename can change both.

## Validation and limits

- `npm test`: 166 passed.
- `npm run build`: passed.
- Android host tests were attempted but the Gradle wrapper could not create its lock in the existing user-level Gradle cache under the workspace sandbox; no Android tests were run in this review.
- No signing build, phone, live photo, external provider, or physical power-loss test was attempted.

The native rename findings warrant focused automated regression and fault-injection tests as part of the fix. The existing host tests cover happy-path rename/revert, collisions, automatic suffixes and one forward ORF failure, but do not cover these interruption, replacement and partial-revert cases.
