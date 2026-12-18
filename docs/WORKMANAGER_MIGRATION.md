# AndroidX WorkManager migration

## Summary

Amaze migrated its long-running file operations from five foreground
`Service` implementations to AndroidX WorkManager `CoroutineWorker`
implementations:

| Former service | Worker |
|---|---|
| `CopyService` | `CopyWorker` |
| `EncryptService` | `EncryptWorker` |
| `DecryptService` | `DecryptWorker` |
| `ExtractService` | `ExtractWorker` |
| `ZipService` | `ZipWorker` |

The migration also removed the shared service infrastructure used by these
operations, including `AbstractProgressiveService`, `ServiceWatcherUtil`,
`CustomServiceConnection`, service binding in `ProcessViewerFragment`,
service-owned broadcast cancellation actions, and the migrated service
declarations from the application manifest.

The FTP server remains a manifest-declared foreground service and was not
part of this migration.

## Architecture

### Operation records are the source of truth

`OperationRepository` and the Room `OperationDatabase` persist one operation
record for every scheduled request. An operation has a stable UUID,
WorkManager work UUID, operation type, lifecycle state, progress totals,
notification ID, failure information, and cancellation state.

Requests are stored separately in typed JSON payloads. WorkManager input
contains only the operation ID. This keeps source lists, archive entries,
open-mode values, and credentials out of `WorkInfo.Data`, whose size and
replacement semantics are unsuitable for those values.

The process viewer observes operation records rather than service binders.
It no longer depends on live `Service` objects for progress or completion,
so it can recover through activity recreation and app process recreation.

### Typed schedulers and unique work

Each operation family has a scheduler:

- `CopyOperationScheduler`
- `CryptoOperationScheduler`
- `ExtractOperationScheduler`
- `ZipOperationScheduler`

The schedulers validate and persist the typed request, attach a
WorkManager UUID to the operation record, and enqueue a one-time request
under a unique name derived from the operation ID. Independent operations
of the same type can therefore run concurrently.

Launch call sites now create durable requests directly:

- Copy and move: paste tasks, `MainActivity`, and `AppsRecyclerAdapter`
- Extraction: decompression and compressed-explorer flows
- ZIP creation: `MainActivityHelper`
- Encryption and decryption: encryption/decryption UI flows

### Workers own execution, not scheduling state

The Workers load and validate the Room operation and persisted request,
atomically claim queued work, set a foreground notification, run extracted
operation logic, persist terminal state, and return a corresponding
`Result`.

`OperationExecutionGuard` serializes work for a single operation ID. This
prevents duplicate or reconciler execution paths from racing with each
other.

Worker classes share the following adapters:

- `OperationProgressReporter` for database, `WorkInfo`, and notification
  updates
- `OperationCancellationChecker` for repository and Worker cancellation
- `OperationNotificationController` for foreground, progress, completion,
  failure, and cancellation UI
- `OperationReconciler` for terminal state and missing queued work

## Coding and design decisions

### Extract algorithms from Android execution

Copy, ZIP, extraction, and crypto algorithms live in operation runners rather
than in the Workers themselves. Workers are lifecycle adapters; runners retain
the existing filesystem, root, SAF, open-mode, conflict, and archive behavior.

This keeps scheduling and process lifecycle testable without Android
`Service` instances and allows the same runner to be exercised directly or
through WorkManager.

### Durable progress and bounded history

`WorkerOperationProgressReporter` writes operation progress to Room,
updates `WorkInfo` progress, and throttles foreground notification updates.
It also records bounded progress samples. A per-operation watchdog preserves
stalled/resumed behavior previously provided by `ServiceWatcherUtil`.

Progress totals use `-1` for unknown totals. Concurrent operations maintain
separate notification IDs, progress values, cancellation requests, and
work IDs.

### Cooperative per-operation cancellation

`OperationCancellationReceiver` identifies an operation from an immutable
operation-ID extra, persists its cancellation request, deletes crypto or
extraction credentials when applicable, and cancels that operation's Work
ID.

Operation runners check cancellation at operation boundaries and in bounded
copy/archive loops. Cancellation must propagate as `CancellationException`;
it must not be swallowed by broad exception handling.

### Copy and move source safety

Copy source deletion is separate from target writing. Move logic never deletes
the source after a failed or cancelled target write.

Root move and copy use the existing root commands. Normal and interrupted
root operations were tested with app-level root access. For copy and move
process death, the Worker recovery path marks a recreated running operation
as `FAILED` with `copy_interrupted` when the app process is lost.

### Crypto credentials

Crypto passwords are not stored in `WorkInfo.Data`, persisted JSON request
payloads, logs, notifications, or saved instance state.

`CryptoOperationScheduler` stores a short-lived password through
`OperationCredentialStore` using an Android Keystore-backed design and
references it only by operation ID. Password `CharArray` values are cleared
after enqueue and Worker credential reads. The Worker deletes the credential
in a `finally` block or terminal cleanup path.

Cancellation, process interruption, missing credentials, and reconciliation
also have explicit credential cleanup behavior. A missing readable credential
produces an actionable failure instead of silently retrying with an empty
password.

### Extraction password retries

Extraction password failures create a separate retry operation instead of
continuing under the original operation. The retry payload carries the
operation reference and credential reference needed for that attempt.
Password data follows the same short-lived credential-store and cleanup
rules as crypto operations.

### Process-death and reconciliation behavior

When WorkManager recreates a Worker for an operation already persisted as
running or stalled, the Worker detects its matching work ID and persists an
explicit interrupted failure instead of replaying file output from the
beginning.

`OperationReconciler` observes active operation records and WorkInfo.
It reconciles finished WorkInfo, marks missing queued work after a grace
period, and removes credentials for interrupted or failed crypto/extraction
work.

### Foreground notifications

`OperationNotificationController` builds unique per-operation foreground and
failure notifications. Android 13 and newer notification permission is
checked before posting progress or failure notifications. Foreground
notifications retain the existing cancellation action and failed-operation
navigation.

WorkManager's foreground service is used for Android execution; operation
state and request data remain in Amaze's repository.

## Validation

The migration work was validated with targeted unit and Robolectric tests,
instrumented API 36 emulator tests, and formatting/lint checks.

- 93 migration unit and Robolectric tests passed.
- Crypto round-trip and foreground-notification tests passed.
- Extraction and password credential tests passed.
- Persisted SAF copy/move passed.
- Normal root copy/move passed.
- ZIP, root copy, and root move process-death recovery passed.
- All staged test fixtures were cleaned.
- `./gradlew spotlessCheck` passed.
- Play debug lint passed after the notification-permission guard was added;
  remaining lint findings outside the migration were not changed.
- R8 completed for both Play and F-Droid release variants.