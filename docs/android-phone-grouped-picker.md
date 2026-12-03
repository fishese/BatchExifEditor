# Grouped phone picker acceptance

Use a connected Android 10 or newer target phone, Node.js 22 or newer, and the Android SDK command-line tools. The existing `testexif` folder must be directly under primary internal storage. Each run uses two fresh synthetic edit fixtures and the temporary `cc.fishese.photometadataeditor.phoneacceptance` package. Folder acceptance adds a third synthetic JPEG that stays unassigned.

Build the app and instrumentation APKs from the repository root. The opt-in package uses the Android debug signing configuration.

```powershell
npm run build
npx cap sync android
Push-Location android
try {
    .\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest -PpmePhonePickerAcceptance=true -PpmeWriteAcceptance=true
    if ($LASTEXITCODE -ne 0) { throw 'Acceptance APK build failed' }
} finally {
    Pop-Location
}
```

Set `$env:ANDROID_ADB` to the SDK's `adb` executable, `$env:ANDROID_APKANALYZER` to its `apkanalyzer` executable, and `$env:ANDROID_SERIAL` to the authorized phone's serial. Leave the phone unlocked, then run the following from the repository root in an interactive terminal. The package checks protect against installing a regular build that was written to the same output path.

```powershell
$app = 'cc.fishese.photometadataeditor.phoneacceptance'
$appApk = 'android/app/build/outputs/apk/debug/app-debug.apk'
$testApk = 'android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
if ((& $env:ANDROID_APKANALYZER manifest application-id $appApk) -cne $app -or $LASTEXITCODE -ne 0) {
    throw 'The app APK is not the isolated acceptance package'
}
if ((& $env:ANDROID_APKANALYZER manifest application-id $testApk) -cne "$app.test" -or $LASTEXITCODE -ne 0) {
    throw 'The test APK is not the isolated instrumentation package'
}
foreach ($package in @($app, "$app.test")) {
    if ((& $env:ANDROID_ADB -s $env:ANDROID_SERIAL shell pm path $package) -match '^package:') {
        throw "Review the existing temporary package $package before proceeding"
    }
}
& $env:ANDROID_ADB -s $env:ANDROID_SERIAL install $appApk
if ($LASTEXITCODE -ne 0) { throw 'Acceptance app installation failed' }
& $env:ANDROID_ADB -s $env:ANDROID_SERIAL install $testApk
if ($LASTEXITCODE -ne 0) { throw 'Acceptance instrumentation installation failed' }
$env:PME_PHONE_TEST_FOLDER = 'testexif'
$env:PME_PHONE_SELECTION = 'files' # Set to 'folder' to exercise Choose photo folder.
node scripts/android-phone-grouped-picker.js --run
```

When prompted, grant original-photo access to the temporary app and select `Internal storage > testexif` to grant access for creating the fixtures.

- With `files`, select the two exact generated names together in the separate Android multi-select picker. Either the exact primary-storage documents or their matching primary-media document entries can qualify, depending on the picker route and its grants.
- With `folder`, confirm `Internal storage > testexif` again from the app's **Choose photo folder** action. The normal app scan reads JPEG metadata in that folder. The script checks the persisted folder selection has all three fixtures and no assignments. Only the first two fixtures enter the prepared write review and the confirmed batch. The runner does not export other folder entries or their metadata.

The runner checks the single, two-photo batch result, EXIF time and offset, GPS, XMP description, and both restart and rescan locks. It compares the independently read shared bytes with each distinct private original before edits, with each staged hash after Apply, and with each original again after UI Restore. In folder mode the unassigned synthetic file must independently match its original SHA-256 at all three checkpoints. Other folder entries are excluded from the exact confirmed batch and do not undergo byte comparison. Each host read uses only the exact synthetic path and Node.js computes SHA-256 on the host. The final instrumentation check verifies all fixture bytes and both restored write records before deleting any shared fixture. The runner then uninstalls the two temporary packages.

On failure, retain the isolated app, its private originals and write records, and any remaining synthetic JPEGs for diagnosis. The runner performs no recovery or file cleanup in its error handler. Android exposes one document deletion at a time, so if deletion itself fails, a previously verified fixture may already be gone. The app stays installed in that case and preserves the private originals.

If provisioning stopped after the permission and folder grants but before creating any fixture or private fixture state, resume using `node scripts/android-phone-grouped-picker.js --resume-provisioning FIRST_ID SECOND_ID`. Keep the same selection mode and append `UNASSIGNED_ID` for a folder run. Use the printed fixture IDs in order, without the filename prefix or extension. The runner checks the saved run marker, grants and filename availability before creating any fixture. Runs with existing fixture state require diagnosis.

If both edits committed and neither restore started, run `node scripts/android-phone-grouped-picker.js --resume-restore FIRST_ID SECOND_ID`. Keep the same selection mode and append `UNASSIGNED_ID` for a folder run. It checks the two committed journals and the exact edited hashes before opening the saved selection and restoring. It can continue after the post-Apply rescan already cleared the lock. If either edit fixture is changed or already restored, the runner stops for diagnosis and preserves the evidence.
