# Release EXIF acceptance smoke (emulator only)

Status: 2026-12-03, the then-installed non-debuggable version-code-2 candidate passed the scoped target-phone folder and individual-selection workflows recorded in [the current status](m0a-status.md), using synthetic files, with independent metadata and byte-exact restore checks. The installed version-code-3 update subsequently passed focused release-build XMP tests on the phone; its full write workflow has not been rerun. The earlier emulator smoke below used a different, explicitly emulator-only probe. Sources: `web/main.jsx`, `scripts/android-release-exif-probe.js`. No private sample was used for these synthetic workflows.

A second synthetic release smoke exercised a shared Unicode session, Apply, independent XML/ExifTool readback and exact Restore. The native file-picker implementation subsequently selected and appended a synthetic session in a non-debuggable emulator build; both sessions survived a cold restart. The later camera-XMP terminator fix was rebuilt into the signed candidate before the phone workflows documented above. The emulator write smoke itself has not been rerun after that fix.

The existing CDP UI checks require a debuggable WebView. For the non-debuggable EXIF-only release, use Android UIAutomator accessibility or manual UI and independent file reads. The probe has no input or write commands, no `run-as`, and no instrumentation. It checks the explicit serial, exact AVD name `pme-exif-qa`, `ro.kernel.qemu=1`, and installed package flags before each read. It rejects phones and debuggable packages. Installed package flags do not establish the expected signing certificate or the EXIF-only feature configuration: verify those separately against the intended built APK before acceptance.

## Preparation and evidence

Use only an already provisioned `pme-exif-qa` emulator. Never substitute a phone serial. Set `ANDROID_ADB` to the existing adb executable and `ANDROID_SERIAL` to that emulator's exact `emulator-NNNN` serial. Generate a fresh 32-character lowercase hex ID. The only authorized shared-storage fixture is:

`/storage/emulated/0/testexif/pme-release-exif-<ID>.jpg`

Prepare a tiny synthetic JPEG from the committed `test/fixtures/synthetic-baseline.jpg`; give the synthetic copy a known EXIF original capture time using an existing local metadata tool. For example use `2025:04:13 09:00:00`, matching digitized time, and `+08:00`. Keep its baseline bytes and independently inspected metadata locally. Provisioning is deliberately outside this read-only probe: verify the emulator identity before copying, refuse an existing destination, and never select the whole `testexif` folder when other files are present. Do not use ignored photo samples. Do not clear app data, uninstall, remove backups, or delete fixture/evidence on failure.

Run each checkpoint from the project root (replace `<ID>` with the same ID):

```powershell
node scripts/android-release-exif-probe.js baseline <ID>
node scripts/android-release-exif-probe.js prepared <ID>
node scripts/android-release-exif-probe.js applied <ID>
node scripts/android-release-exif-probe.js restored <ID>
```

These commands read an existing fixture; they do not create it or advance the app workflow. Each checkpoint writes a timestamped local JPEG, independent host SHA-256, package dump, and accessibility hierarchy under ignored `.tools/release-exif-smoke/<ID>/`. Artifacts are retained if a later check fails. Phase labels are operator checkpoints, not automatic pass assertions. The UI dump uses `/dev/tty`, so it creates no shared-storage XML file; if unsupported by that emulator, stop and retain the already saved bytes/hash. A UI hierarchy's presence alone does not prove the WebView controls are exposed.

## UI workflow and required checks

1. In the app choose **Select photos** and select only the unique fixture. Confirm the displayed filename and photo count of one. Capture `baseline` evidence before preparing edits.
2. Choose **Add session manually**, enter a unique session name, local start time `2025-04-13 09:00:00`, and a suitable duration. Leave GPS and description empty for EXIF-only time editing. Choose **Add session**. Assign the one fixture explicitly to that session in the photo assignment controls; inspect the resulting assignment in the review.
3. Set **Camera clock error in seconds** to `10`, confirm the local session times, set **Batch site IANA timezone (optional)** to `Asia/Singapore`, and confirm the timezone. Choose **Keep existing EXIF GPS**, leave filename estimates disabled, and ensure the reviewed edit has no GPS, description, rename, or filesystem-time operation.
4. Choose **Create review snapshot**, **Check original photo access**, then **Prepare drafts for assigned photos**. Confirm original access succeeds and the exact prepared time is `2025:04:13 08:59:50` with offset `+08:00`. Capture `prepared`; its whole-file SHA-256 must equal `baseline`.
5. Select only the fixture's prepared draft, choose **Review selected drafts**, and inspect the one-photo reviewed batch. Choose **Apply reviewed edits** only after verifying its filename and proposed values. Accept the app's confirmation for exactly one photo. Capture `applied`; its SHA-256 must differ from `baseline`. Independently inspect saved JPEG metadata and compare JPEG coded-image fingerprints with the baseline, using the existing `src/jpeg-fingerprint.js` tool and a local EXIF parser. A changed whole-file hash by itself does not verify the intended EXIF values or preservation.
6. Close and reopen the app normally. Choose **Refresh saved drafts**, find only the unique fixture, choose **Check write record**, and confirm the committed record and backup. Choose **Restore original backup** and verify the confirmation names this fixture. Capture `restored`; its SHA-256 must exactly equal `baseline`. Confirm **Original restored** in the app. Retain original backup and evidence until all checks are reviewed.

This verifies restart plus committed-backup restoration. It does not establish recovery during an interrupted write/restore; that needs a separate guarded interruption design and cannot be claimed from this smoke.

## Remaining automation discovery

Before adding `adb input`, inspect saved UI hierarchies on the actual release for: the **Select photos** control; native picker provider/search/multi-select/confirmation behavior; manual editor's field labels and date/time input behavior; per-photo assignment selector and session option; local-time and timezone checkboxes; GPS policy selector; original-access permission dialogs; per-draft selection checkbox; one-photo Apply confirmation; and the unique draft row's **Check write record**/**Restore original backup** controls and confirmation.

Static React labels establish intended names, not Android accessibility selectors or screen coordinates. Require unique matches scoped to the expected package and unique fixture row. If controls are missing or ambiguous, stop before any tap or text entry; do not fall back to guessed coordinates, DOM injection, CDP, or a debug APK. No unattended Apply/recovery driver is implemented until that live discovery succeeds.
