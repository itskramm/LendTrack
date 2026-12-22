# LendTrack account sync

This build uses the Firebase project already selected by google-services.json. The ledger lives under
`lendtrack/{uid}/ledgerV8` in Realtime Database. Documents remain in Firebase Storage under
`users/{uid}/borrowers/{borrower}/documents`. Each UID has a local Room cache. Sign in with the same Firebase account on both devices.

## Upgrade order

1. Back up the original device and export the existing Firebase data and rules privately. Keep the original signed in during the upgrade. Stop edits on older app versions.
2. Test the build and rules on synthetic accounts. Compare the proposed rules with any other applications using this project. The supplied database rules allow owner reads and only v8 ledger writes. Existing clients cannot continue uploading to the legacy paths with these rules. Storage rules cover borrower images only. The proposed Firestore rules deny all access to the unused Firestore service.
3. After review, deploy just the database and Storage rules with `firebase deploy --only database,storage --project lendtrack-239a1`. Review Firestore separately. Repository changes alone do not deploy rules.
4. Upgrade the **original signed-in device first**. Confirm ownership only if all the device records are yours. If signed out on the first upgrade launch, the old unowned database is preserved separately and needs manual recovery. Do not uninstall or clear app storage.
5. Check Settings for successful synchronization. Compare borrower counts, loans, fees, and payments with the original records before adding a second device. Then sign in on the other upgraded device.

The original local copy takes precedence for matching borrower IDs on initial bootstrap. Older cloud-only records can import if the paid amounts reconcile. Pending legacy deletions suppress automatic legacy import. The old nodes are retained. Later client versions read the v8 ledger. Avoid running old and new versions together.

## Conflict handling

The client compares a borrower and dependent financial rows with the last acknowledged copy and the current remote copy. Independent borrower changes can merge. Conflicting changes to the same borrower are held for review. The app does not merge concurrent financial edits or offer automatic resolution. Preserve both devices and reconcile against receipts before continuing. Do not clear storage to resolve a conflict. Missing legacy payment splits block reversal unless the only recorded payment matches all paid rows.

The current implementation reads a full account ledger and compares borrower snapshots. It is intended for small ledgers. The rules cap each encoded record at one million characters. While the app runs, Firebase changes and local writes trigger automatic sync. WorkManager schedules network-constrained recovery after writes and a periodic check every 15 minutes. Android may defer background work. Opening the app also triggers a check. A force-stopped app must be reopened.

## Verification

- Run `python3 tools/check_ledger.py` for SQLite migration, constraints and DAO checks.
- Run `./gradlew testDebugUnitTest assembleDebug assembleDebugAndroidTest` with JDK 17 and Android SDK 35. Run `./gradlew connectedDebugAndroidTest` on a disposable emulator. The Room test uses two in-memory databases.
- With synthetic Firebase accounts, confirm that device B restores device A's loan, a partial payment updates both devices, reversal restores every fee, and deletion survives reconnection. Change separate borrowers offline and reconnect, then try conflicting edits on one borrower. Verify a different account cannot see the first account’s records or images.
