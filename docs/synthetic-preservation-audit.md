# Offline synthetic preservation evidence

Status, 2026-12-02: the opt-in Android preparation passed on the dedicated emulator and the target phone, for both GPS keep and replace. Independent ExifTool comparisons and strict XML parsing passed for the exported synthetic copies. The full staging suite also passed on the phone, with opt-in cases skipped in the ordinary run and the preservation export run separately. These checks cover this synthetic fixture, not arbitrary camera metadata or other providers.

Sources: `scripts/create-preservation-fixture.py`, `scripts/audit-synthetic-preservation.js`, `test/synthetic-preservation.test.js`, and `DescriptionStagePreparationInstrumentedTest#exportsRichSyntheticPreservationCopiesForIndependentAudit`.

## Repository fixture

`android/app/src/androidTest/assets/synthetic-preservation.jpg` is test source material. The generator reads only `test/fixtures/synthetic-baseline.jpg` and constructs EXIF capture/digitization time, offsets/subseconds, orientation 6, synthetic make/model, allowed GPS coordinates/version/direction, an IFD1 embedded JPEG thumbnail, a real Pillow/LittleCMS sRGB ICC profile and a nonempty binary trailer. Pillow independently decoded the 16×16 fixture, orientation and sRGB profile. The thumbnail is the repository baseline JPEG, not a separate camera preview. No user photo or downloaded profile is used. Regeneration requires an existing Pillow installation and is unnecessary for normal tests:

```powershell
python scripts/create-preservation-fixture.py
node --test test/synthetic-preservation.test.js
```

The ICC creation date is fixed; Pillow/LittleCMS version changes can still change profile bytes. Review regenerated fixture changes. MakerNotes and manufacturer preview directories remain uncovered: a made-up opaque payload would not establish valid vendor offsets or realistic preservation, so this case does not fabricate one.

## Opt-in Android preparation

The exact test method requires a fresh 32-character lowercase hex `pmePreservationAuditId` instrumentation argument. Without it, the test skips. It uses only the packaged synthetic test asset and private test copies, opens no providers and writes no source URIs. The host commands below never invoke ADB or Gradle.

Both cases correct `2026:02:24 00:00:05.123 +08:00` by ten seconds and write `珊瑚 🐢`; GPS is kept or replaced by `-12.345678, -45.123456`. They require `MATCHES_DRAFT`, zero warnings and unchanged source/reference bytes. The test also requires valid unsupported GPS altitude and an invalid TIFF root pointer to throw before changing private draft/reference/source bytes. Rejection is not converted into acceptance or a weaker preservation rule.

Successful exports remain in target app cache:

```text
pme-preservation-keep-before-<ID>.jpg
pme-preservation-keep-after-<ID>.jpg
pme-preservation-replace-before-<ID>.jpg
pme-preservation-replace-after-<ID>.jpg
```

Existing exports are never overwritten. Failure stops the test; earlier successful cache exports remain, while temporary per-case fixture directories are cleaned by the existing harness. No skip or mere presence of files constitutes success. Retain the instrumentation result. Obtain only these exact exports through the existing private-export workflow and place them unchanged in `.tools/preservation-audit/<ID>/`. This audit implements no device export or cleanup.

## Independent host readback

Set `EXIFTOOL` to an existing local ExifTool executable, then run from the repository root:

```powershell
node scripts/audit-synthetic-preservation.js <ID> keep
node scripts/audit-synthetic-preservation.js <ID> replace
```

Each command accepts only the fixed evidence directory and synthetic filenames for that ID and refuses before bytes differing from the repository asset. It requires a changed after file, exact expected capture/offset/subsecond values, Unicode description, first-edit provenance, coordinates and recorded direction. Full ExifTool metadata inventories reject reported diagnostics, duplicate JSON keys and unrelated differences. Thumbnail relocation is permitted only after independently extracted bytes match. ICC bytes, thumbnail bytes, coded-image fingerprint and trailer fingerprint must match exactly; inputs are bounded below 64 KiB. Filesystem and derived values are excluded by the existing inventory comparator; filesystem times are not verified.

Host tests exercise diagnostic/duplicate-key rejection, path bounds, fixture structure, both GPS policies, unrelated changes and unverified thumbnail relocation. They do not execute AndroidX or substitute for ExifTool. The independent audit exposed invalid XML surrogate references for supplementary Unicode characters; the serializer now produces scalar references and strict XML readback verifies the output. Vendor MakerNotes and manufacturer preview directories remain uncovered by this fixture. Provider writes, restoration and release UI have separate scoped evidence in `docs/m0a-status.md`. Investigate failures; do not widen the allowlist to obtain a pass.
