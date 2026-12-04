# Photo Metadata Editor handoff

Status recorded 2026-12-04. This is a starting point for a new session; check the repository and the user's latest feedback for current state.

## Current state

- The project is an offline Android JPEG metadata editor for DiveFrame session exports and manual sessions. On supported primary internal-storage providers it can review and apply capture-time, EXIF GPS and XMP description changes, keep verified private backups, and restore original bytes.
- The user is dogfooding the app and may report issues before asking for further feature development. The existing development heartbeat was paused during dogfooding; leave it paused until the user requests otherwise. Do not assume the phone is connected or interrupt their use of it.
- Signed internal candidate version code 13 (`1.0-exif-internal.12`) was built from `master` and installed directly over version 12 on the phone. Version 13 adds default **dive-start relative time alignment** (`src/dive-time-alignment.js`: the earliest photo assigned to each dive aligns to that dive's start time while preserving exact relative intervals and subseconds between photos in that dive; manual camera-time/clock-error mode and per-session clock overrides remain available in collapsible options) and a streamlined **Prepare & Review N photo(s)** one-tap guided flow (automatically running preview → original-byte access → draft preparation → batch review into a highlighted **Ready to apply** card, while collapsing advanced grouping/clock options, original-access details, and saved drafts/backups into `<details>` drawers and adding one-tap **Remove incomplete preparations** cleanup). Its full shared-photo edit/restore workflow has not been repeated end to end on the phone; that workflow passed with synthetic photos on version code 2, and version 7 passed focused GPS replacement and broader private-staging tests on the phone. Check `git status` and `git log` for the current commit before making changes.
- Date alignment defaults to the first available photo day matching the first dive day, preserving relative days; a reference pair can be chosen instead. The day shift affects proposed EXIF capture time as well as grouping. Camera-clock error is an additional residual after alignment. The batch clock controls automatic grouping; an assigned photo can use a per-session residual in the newer local source. Timezone choices require confirmation.
- At the user's direction, replacing GPS writes valid assigned session latitude, longitude and hemisphere references to the usual EXIF fields regardless of differing location values elsewhere. Additional EXIF, XMP or IPTC location values are preserved where verifiable and can remain different. **Keep existing EXIF GPS**, an unassigned photo, or a session without valid coordinates keeps existing coordinates. Do not add a fill-missing check that blocks the requested replacement.
- Shared-photo renaming, including JPEG/ORF pair rename, and deliberate filesystem modification-time correction remain disabled. Tests found that a no-replace rename can move a substituted source inode and descriptor-based hard-link probes were denied on one emulator. Timestamp restart evidence is not sufficient to establish mount continuity. Automatic time-based backup expiry remains deferred; only an opt-in per-batch setting to remove each photo's original backup immediately after a verified Apply (disabled by default) is implemented.

## Safety and testing boundaries

- Never access, list, search, read, write, execute, upload, or reference anything under `D:\PrivateData` or `D:\Private`; ignore the `Z:` drive.
- `D:\keystores` is restricted. Never enumerate or inspect it, modify its contents, or print or copy keys or credentials. Only the project's configured signing build may access the exact keystore specified by the project. Do not search for signing secrets elsewhere.
- The user's phone testing authorization covers small synthetic files inside `/storage/emulated/0/testexif` and the app's or temporary test app's private storage. Do not place, edit or delete shared-storage files elsewhere. Verify the exact device, paths and fixtures before acting; do not clear app data or uninstall the main app, since its private backups would be lost. Group noncritical physical-device tests and avoid interrupting the user.
- The user's sample folder, attachments, signing configuration, local tools and build output are Git-ignored. Treat knowledge derived from Git-ignored material as local-only unless explicitly approved; never commit, upload or reproduce private sample data or secrets.
- The existing knowledge vault is `D:\Projects\~ObsidianVault`. Before substantial work, if available, read its `AGENTS.md`, `Home.md`, project index and `Projects/Photo Metadata Editor.md`. Update the existing project note for durable changes, following its privacy and provenance rules; do not create a remote copy.
- The latest local test run passed 163 JavaScript tests and 114 Android host tests, plus headless Chromium UI checks covering date pairing, dive-start relative alignment, per-session draft corrections, batch clock validation, assignment undo/redo, session removal while editing, batch saved-draft check/select controls, compact mobile row alignment, saved session sets (`Save current` / `Clear opened` / `Load`), collapsed advanced/review drawers, one-tap `Prepare & Review` flow, automatic device-timezone fallback, and review invalidation. The UI checks used mocked native bridge responses. Test-only storage experiments have separate evidence and do not authorize photo mutations.

## Useful starting points

- [Current test evidence and limitations](m0a-status.md)
- [User guide and installed-build distinction](user-guide.md)
- [Completion roadmap and historical specification](../plan/photo-metadata-editor-planning-v8.md)
- [Metadata policy](metadata-policy.md)
- [Timestamp transaction design](timestamp-transaction-design.md)
- [Development setup](development.md)

Useful local checks include `npm test`, `npm run build`, and the Android host suite documented in [development setup](development.md). Use a dedicated emulator and synthetic fixtures for integration checks. Do not enable rename or timestamp experiments in the installed app until their reviewed storage and recovery requirements are met.
