# Development

Ordinary Android builds provide read-only review and private drafts. An explicitly enabled acceptance build supports confirmed EXIF edits and recovery; the release gates remain open. Use Node 22 or newer, `npm ci`, `npm test`, and `npm run build`. Run `npx cap sync android` after updating the web build. Android builds require Java 21 and the Android SDK. Do not ship the test spike as the application.

`android-spike/` is an isolated writer experiment. Its debug build uses the ignored project signing configuration if supplied and is unsigned otherwise. The activity expects a JPEG already placed in app-private storage and writes only separate private copies. It is not a production writer and must not be used on original files. The ExifTool/Perl experiment is included only when `PME_EXIFTOOL_SPIKE=1` and a separately prepared, ignored runtime is available; the third-party runtime, its provenance and licenses have not been approved for distribution. Emulator test artifacts and sample-derived data remain local-only.

`src/time-and-assignment.js` implements wall-clock correction and assignment suggestions as pure functions. Time inputs are wall-clock values, not instants: calling code must resolve and confirm the session's time basis before comparing a photo with it. A manual assignment of `null` means a deliberate move to Unassigned and remains locked. `src/timezone.js` reports IANA wall-time gaps and overlaps by sampling nearby offsets; it has not been validated for every historical transition. Confirmed offsets are used for reviewed EXIF capture-time edits; filesystem modification-time correction remains deferred. JavaScript instants have only millisecond precision.

For the local fidelity experiment, install the official Windows ExifTool package under the ignored `.tools` directory, then pass only explicitly authorized JPEGs to `scripts/fidelity-spike.js`. It copies each file to a temporary directory inside `.tools`, edits only those copies, compares the prototype coded-image digest and trailer digest plus ExifTool's extracted MakerNotes, thumbnail, preview and ICC data, and removes the copies. This experiment evaluates ExifTool, not AndroidX. It does not prove full metadata preservation, XMP merge correctness, recovery, or Android compatibility. Do not commit reports generated from ignored samples without explicit review.

`src/recovery-spike.js` simulates interruptions using synthetic files. It is not a production recovery implementation and does not prove Android crash durability, concurrency safety or removable-storage behavior.

## Internal Android release candidate

The EXIF-first sideload candidate uses the `release` build type with `-PpmeExifInternalRelease=true`. Reserve this build for acceptance until the [release gates](../plan/photo-metadata-editor-planning-v8.md#completion-roadmap) are met. The app’s editing gate still requires Android 10 or later. Apply still requires a confirmed batch and verified writable sources on supported primary internal providers. Intentional filesystem modification-time correction and filename changes are disabled.

Use the project-root `keystore.properties` as the signing source. Gradle requires `storeFile`, `storePassword`, `keyAlias`, and `keyPassword` for the opt-in release. A relative `storeFile` resolves from the repository root. Keep the configured key and credentials private. The build rejects the release opt-in when combined with `pmeWriteAcceptance`, `pmePhonePickerAcceptance`, `pmeMtimePrototype`, or injected `android.injected.signing.*` properties.

After building and syncing the web assets, run this from `android` with the project signing configuration in place.

```powershell
.\gradlew.bat assembleRelease -PpmeExifInternalRelease=true
```

Verify `app/build/outputs/apk/release/app-release.apk` with the Android SDK’s `apksigner verify` and check that the APK is non-debuggable. The installed candidate uses version code 3 and version name `1.0-exif-internal.2`; full phone edit/restore workflows were run on version code 2, while the version-3 XMP fix received focused release-build phone tests. Before sideloading, verify the generated `WRITE_ACCEPTANCE` and `MTIME_PROTOTYPE` fields in `app/build/generated/source/buildConfig` for the following builds. Use `:app:generateDebugBuildConfig` and `:app:generateReleaseBuildConfig` to run the checks without packaging each variant.

| Build | `WRITE_ACCEPTANCE` | `MTIME_PROTOTYPE` |
| --- | --- | --- |
| Ordinary debug and release | `false` | `false` |
| Debug with `-PpmeWriteAcceptance=true` | `true` | `false` |
| Debug when only `-PpmeExifInternalRelease=true` is set | `false` | `false` |
| Release with `-PpmeExifInternalRelease=true` | `true` | `false` |

In a disposable checkout without signing configuration, confirm the release opt-in fails while configuring the build. Confirm each incompatible flag is rejected before Gradle loads the signing properties. To test rejection of a signing override, run the configuration-only help task with a dummy property value.

```powershell
$guardOutput = .\gradlew.bat :app:help '-PpmeExifInternalRelease=true' '-Pandroid.injected.signing.store.file=unused-test-path.jks' 2>&1
if ($LASTEXITCODE -eq 0 -or ($guardOutput -join "`n") -notmatch 'pmeExifInternalRelease cannot use injected signing configuration') {
    throw 'The internal release signing override guard did not reject the dummy property.'
}
```

The installed candidate completed scoped synthetic folder and individual-selection edit, restore and rescan workflows on the target phone. This does not establish safety for untested providers, power loss, real disk exhaustion or concurrent external writes; see the [current evidence](m0a-status.md) and [editing guide](user-guide.md).

The test-only release-state instrumentation is separately built with `-PpmeReleaseStateProbe=true` alongside the internal release flag and requires the `pmeReleaseStateProbe=true` instrumentation argument. It is not shipped in the application. It can snapshot and restore private app state, so use it only for an explicitly authorized test and preserve any snapshot until restoration and original grants have been verified.
