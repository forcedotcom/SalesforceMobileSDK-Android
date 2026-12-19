# MobileSync — Salesforce Mobile SDK for Android

This document covers the MobileSync library in `libs/MobileSync`. All classes live under `com.salesforce.androidsdk.mobilesync`.

For cross-platform concepts (architecture, data flows, conflict resolution) see the [workspace-level MobileSync doc](../../../SalesforceMobileSDK-Workspace/docs/mobilesync/README.md).

---

## Table of Contents

1. [Package Overview](#package-overview)
2. [SyncManager](#syncmanager)
3. [SyncState](#syncstate)
4. [SyncOptions](#syncoptions)
5. [Sync-Down Targets](#sync-down-targets)
6. [Sync-Up Targets](#sync-up-targets)
7. [Layout and Metadata Sync](#layout-and-metadata-sync)
8. [SOQL and SOSL Builders](#soql-and-sosl-builders)
9. [JSON-Driven Configuration](#json-driven-configuration)
10. [Testing](#testing)

---

## Package Overview

| Package | Key classes |
|---|---|
| `app` | `MobileSyncSDKManager`, `MobileSyncUpgradeManager`, `Features` |
| `config` | `SyncsConfig` |
| `manager` | `SyncManager`, `LayoutSyncManager`, `MetadataSyncManager`, `QueueSyncUpTask` |
| `model` | `Layout`, `Metadata`, `SalesforceObject` |
| `target` | All sync targets (see below) |
| `util` | `SyncState`, `SyncQueue`, `SyncOptions`, `SOQLBuilder`, `SOQLMutator`, `SOSLBuilder`, `ParentInfo`, `ChildrenInfo`, `BriefcaseObjectInfo`, `Constants` |

---

## SyncManager

`com.salesforce.androidsdk.mobilesync.manager.SyncManager`

Central coordinator. One instance per user + SmartStore. All work runs on a single-thread `ExecutorService`, serializing syncs for a given manager.

### Singleton Access

```kotlin
SyncManager.getInstance(): SyncManager
SyncManager.getInstance(account: UserAccount?): SyncManager
SyncManager.getInstance(account: UserAccount?, communityId: String?): SyncManager
SyncManager.getInstance(account: UserAccount?, communityId: String?, smartStore: SmartStore?): SyncManager
SyncManager.reset()
SyncManager.reset(account: UserAccount?)
```

### State Machine

```
ACCEPTING_SYNCS ──► STOP_REQUESTED ──► STOPPED
        ▲___________________________________|
                  restart()
```

### Sync Methods

```kotlin
// Sync-down: create and run immediately
fun syncDown(
    target: SyncDownTarget,
    soupName: String,
    callback: SyncUpdateCallback?
): SyncState

fun syncDown(
    target: SyncDownTarget,
    options: SyncOptions,
    soupName: String,
    callback: SyncUpdateCallback?
): SyncState

fun syncDown(
    target: SyncDownTarget,
    options: SyncOptions,
    soupName: String,
    syncName: String?,
    callback: SyncUpdateCallback?
): SyncState

// Sync-up: create and run immediately
fun syncUp(
    target: SyncUpTarget,
    options: SyncOptions,
    soupName: String,
    callback: SyncUpdateCallback?
): SyncState

fun syncUp(
    target: SyncUpTarget,
    options: SyncOptions,
    soupName: String,
    syncName: String?,
    callback: SyncUpdateCallback?
): SyncState

// Re-run an existing sync (incremental)
fun reSync(syncId: Long, callback: SyncUpdateCallback?): SyncState
fun reSync(syncName: String, callback: SyncUpdateCallback?): SyncState

// Coroutine wrappers
suspend fun suspendReSync(syncId: Long): SyncState
suspend fun suspendReSync(syncName: String): SyncState

// Ghost cleanup
fun cleanResyncGhosts(syncId: Long, callback: CleanResyncGhostsCallback? = null)
fun cleanResyncGhosts(syncName: String, callback: CleanResyncGhostsCallback?)
suspend fun suspendCleanResyncGhosts(syncId: Long): Int
suspend fun suspendCleanResyncGhosts(syncName: String): Int
```

### Create Without Running

```kotlin
fun createSyncDown(
    target: SyncDownTarget,
    options: SyncOptions,
    soupName: String,
    syncName: String?
): SyncState

fun createSyncUp(
    target: SyncUpTarget,
    options: SyncOptions,
    soupName: String,
    syncName: String?
): SyncState
```

### Query / Management

```kotlin
fun getSyncStatus(syncId: Long): SyncState?
fun getSyncStatus(name: String?): SyncState?
fun hasSyncWithName(name: String?): Boolean
fun deleteSync(syncId: Long)
fun deleteSync(name: String?)
```

### Local Write API and Sync-Up Queue

`createLocal`, `updateLocal` and `deleteLocal` write a record in a record soup and append one entry to the sync-up change queue, in a single SmartStore transaction: both writes happen or neither does.

This section covers the Android API and the behavior of the queue.

#### The queue soup

- The queue is the `mobilesync_queue` soup (`SyncQueue.QUEUE_SOUP`), one per store.
- `SyncQueue.setupQueueSoupIfNeeded(store)` creates it, empty, when a `SyncManager` is created (right after `SyncState.setupSyncsSoupIfNeeded`).
- Apps that never call the write API only see an empty soup. Only a sync up with a `QueueSyncUpTarget` replays it, and a sync down reads it: an `OVERWRITE` sync down drops the queued edits of the records it saves (see the sync down section). Sync-up behavior is unchanged for everyone else.
- The name is not reserved: if the store already has a soup named `mobilesync_queue` whose index specs differ from the expected ones, setup assumes it is an older queue and alters it (re-indexes it). Do not use that name for an app soup (see Known Limitations).

#### Write calls

```kotlin
fun createLocal(soupName: String, record: JSONObject): JSONObject
fun updateLocal(soupName: String, id: String, changes: JSONObject): JSONObject
fun deleteLocal(soupName: String, id: String): JSONObject
```

- All three return the saved record.
- They throw `MobileSyncException` (nothing is written) on invalid input or failed writes.
- They block while holding the database lock, like other SmartStore calls, and do not require the manager to be accepting syncs.
- The record soup must exist and index `Id`. The dirty flags (`__local__`, `__locally_created__`, `__locally_updated__`, `__locally_deleted__`) can be indexed as the app prefers: the default `LEAVE_IF_CHANGED` check recognizes a dirty row by its flags whether they are indexed as strings or not (an unindexed boolean `__local__` is protected too). A row that has a queued entry (same soup, same record id, either form of the id) is dirty whatever its flags read, so a `__local__` indexed as an integer, which SmartStore leaves NULL for a boolean, is protected too. A sync down that overrides `getIdsToSkip` replaces that check.

| Call | Record write | Flags set | Queue entry |
|---|---|---|---|
| `createLocal` | Inserts the record (`attributes.type` required; `Id` absent or a local id, generated when absent; the input is not modified) | `__local__` and `__locally_created__` true, `__locally_updated__` and `__locally_deleted__` false | `kind` `CREATE`, `changes` = all non-internal fields |
| `updateLocal` | Merges `changes` into the stored record | `__local__` and `__locally_updated__` true; `__locally_created__` preserved | `kind` `UPDATE`, `changes` = the given fields only |
| `deleteLocal` | Keeps the record in its soup (soft delete) | `__local__` and `__locally_deleted__` true; others unchanged | `kind` `DELETE`, no `changes` |

Rules:

- `changes` must not be empty and must not contain internal fields (`Id`, `attributes`, `_soup*`, the dirty flags, `__last_error__`, `__sync_id__`, `__display__`).
- To clear a field pass `JSONObject.NULL` (`put(key, null)` removes the key from a `JSONObject` instead).
- `updateLocal` and `deleteLocal` fail if the record is missing, already flagged deleted, or has no non-empty `attributes.type` (an entry without `sobjectType` could never be replayed). Nothing is written.
- `deleteLocal` only flags the record and queues a DELETE. The record is removed when that DELETE is replayed.
- `__display__` is neither written nor refreshed.
- Local ids are unique in the store (they are used as references between soups). `createLocal` rejects a caller-supplied id already used by a record of another soup or by a queue entry of another soup. Generated local ids go through the same check.
- A record soup must use either queue-based or flag-based sync up, never both. The write API sets the dirty flags that flag-based sync up reads, and a flag-based sync up does not read the queue.

#### Queue entries

An entry is `{sequence, soupName, recordId, sobjectType, kind, changes, status: "PENDING", attempts: 0}`.

| Field | Notes |
|---|---|
| `sequence` | Integer allocated in the write transaction (highest + 1, from 1): unique, increasing in write order across all record soups. Order entries by it |
| `status` | `PENDING` or `PARKED` |
| `attempts`, `lastError` | Written by replay: the count and the error of the last failed attempt |
| `base`, `parentRef` | Indexed. The write API does not write them yet; replay rewrites `parentRef` when present |
| `plainCreate`, `acceptedUnresolved` | Boolean markers written by replay on a CREATE (see Temp-id remapping and the 404 handling below) |

Index specs: `sequence`, `attempts` (integer); `soupName`, `recordId`, `sobjectType`, `kind`, `status`, `parentRef` (string); `changes`, `base`, `lastError` (json1).

#### Running a queue sync: `QueueSyncUpTarget`

A queue sync is a normal sync up whose target is a `QueueSyncUpTarget` and whose soup name is `SyncQueue.QUEUE_SOUP`.

- `SyncManager.runSync` picks `QueueSyncUpTask` for it.
- `syncUp(target, options, SyncQueue.QUEUE_SOUP, name, callback)`, sync names, `reSync(id)` and `reSync(name)` work as for any sync up.
- The target persists with `androidImpl` like other targets, so a re-sync rebuilds it.
- `reSync` keeps the target options together with `mergeMode` and `fieldlist`.

```kotlin
val target = QueueSyncUpTarget(externalIdFieldName = null) // optional upsert key for CREATE
syncManager.syncUp(target, SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, "queueSync", callback)
```

Constructor (`@JvmOverloads`):

```kotlin
QueueSyncUpTarget(
    externalIdFieldName: String? = null,
    idFieldName: String? = null,
    modificationDateFieldName: String? = null,
    onPermanentError: QueueSyncUpTarget.PermanentErrorPolicy = PermanentErrorPolicy.PARK,
    maxAttempts: Int = 0
)
```

| Parameter | Notes |
|---|---|
| `externalIdFieldName` | Upsert key for CREATE entries; `null` means always a plain `POST` |
| `idFieldName` | Must be `Id` (or `null`). Any other value throws `IllegalArgumentException` (`requireIdField()`): the write API stores and looks up records under `Id` |
| `onPermanentError` | `PermanentErrorPolicy.PARK` (default) or `STOP` |
| `maxAttempts` | `0` (default) means never park on attempts. Negative throws `IllegalArgumentException` |

JSON (`asJSON` / restored from JSON):

- Keys `onPermanentError` (the enum name) and `maxAttempts`. They are part of the target, not of `SyncOptions`.
- `createFieldlist` and `updateFieldlist` are dropped on load and never persisted: queue syncs send every changed field of the entry, except the configured modification date field of the target: `updateLocal` accepts and queues a change to it, but the replay leaves it out (like any `CREATE` or `PATCH` of a sync up), so the entry clears without sending that value. A change containing `Id` is rejected by `updateLocal` before anything is written.
- Invalid persisted values fall back to the defaults with a warning in the log, so a sync always loads: an unknown policy, or a `maxAttempts` that is negative, not a number, not integral or out of `Int` range. `Int`, `Long` and other integral numbers are accepted.

Android-specific behavior:

- A stop requested while a destination lookup is in flight ends the sync (`STOPPED`) before the write that follows it is sent.
- Only one queue replay runs at a time per store (a lock held for the whole run, taken before the queue is read), so two sync managers on the same store never send the same entry twice.
- Flagged records without a queue entry are never touched.

#### Temp-id remapping

When a `CREATE` of local id `L` returns server id `S`, one transaction (together with removing the replayed entry):

1. Rewrites the record in place by soup entry id (`Id` = `S`; the dirty flags are recomputed from the entries that remain for the record, so `__local__` stays true while any pending or parked entry is left for the record and is cleared only when none is, and `__locally_updated__` stays true only while an `UPDATE` is left among them: a `CREATE` followed by a `DELETE` leaves `__local__` true and `__locally_updated__` false until the `DELETE` is replayed). If a row with `Id` = `S` already exists (an upsert onto a stored record, or a sync down got there first), that duplicate row is removed: no second row is created.
2. Replaces `recordId` = `L` by `S` in the entries of **the same soup** only (pending and parked).
3. In entries of **any soup**, replaces `parentRef` and the **top-level** `changes` values that are exactly `L` (a lookup field to the new record). Nested values and substrings are not touched. Matching uses decoded values, so ids that need JSON escaping are remapped too. When the local id `L` is used by rows or entries of two or more soups (legacy data), the remap done by a sync down is skipped: it cannot tell which record a reference means.
4. Sets `plainCreate` on a pending `CREATE` whose external id field held exactly `L`, so it stays a plain `POST` and is not turned into an upsert on `S`. After a 404 re-create the replaced id is an old server id, which stays a valid upsert key: the external id field of a pending `CREATE` keeps that value (it is not rewritten in the entry nor mapped at send time), and the other fields holding the old id are rewritten.

The 15- and 18-character forms of a server id are one record. The `(soupName, localId) -> serverId` map of the run is applied to later requests of the same run; it is not persisted, because the rewrite above already persisted every completed `CREATE`. Local ids are unique store-wide, because references are rewritten across soups: `createLocal` rejects a caller-supplied id already used by a record or an entry of another soup.

#### Parked entries

A parked entry has `status` `PARKED` and is never replayed or counted in `totalSize`. Its dependants (later entries of the same record, entries that refer to it, upserts on the same external id, and any `UPDATE` that gives that external id to a record, alone or with other fields: the parked upsert would land on that record at the next run and overwrite what was sent to it before) are parked with it. A parked dependant makes only the entries queued **after it** wait: an earlier independent entry of the same record is still sent.

- There is no public inspection, unpark or discard API yet. Query the queue soup with SmartStore, for example:

```sql
SELECT {mobilesync_queue:_soup} FROM {mobilesync_queue}
WHERE {mobilesync_queue:status} = 'PARKED' ORDER BY {mobilesync_queue:sequence}
```

- Each entry carries `attempts`, `soupName`, `recordId` and `kind`. `lastError` is the error of the replay, local (such as a missing record, parked before any request) or from the server. A dependant parked before any send (because the entry it depends on is parked) has none, so read it as optional (`optString`).
- Putting entries back to `PENDING` is internal for now (`SyncQueue.unpark`, `internal`). The next run then sends them in `sequence` order.

#### Tests

```bash
./gradlew :libs:MobileSync:connectedAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest
```

Network-free classes: `QueueSyncUpTaskTest`, `QueueErrorPolicyTest`, `QueueSyncDownConsistencyTest` (package `com.salesforce.androidsdk.mobilesync.manager`) and `SyncQueueTest` (package `com.salesforce.androidsdk.mobilesync.util`). `QueueSyncUpOrgTest` needs org credentials in `shared/test/test_credentials.json`.

### Known Limitations

Android-specific:

- `QueueSyncUpTarget` rejects any `idFieldName` other than `Id`. The write API requires an indexed `Id` in the record soup. A custom `idFieldName` is supported only for records saved by sync down.
- `mobilesync_queue` and `syncs_soup` are not reserved: setup alters the indexes of an existing soup with one of these names if its schema differs, so an app must not own a soup with either name. Marker-based ownership for both soups is tracked as W-25146001 (iOS) and W-25146003 (Android).
- Lookup fields in the record-soup copies of later, still-unsent records keep the local id. Their queue entries are remapped (that is what is sent) and the copies heal on the next sync down. Tracked as W-25080581 (iOS) and W-25080584 (Android).
- Queue entries are keyed by the record's `Id`. A sync down whose target uses another `idFieldName` drops the entries of the `Id` of the row the save replaced (read before the save, along the dotted path of `idFieldName` like SmartStore's upsert; none for a new row), not the entries of the id field's value, which can belong to an unrelated row.
- A sync-down save whose SmartStore write returns `null` without an exception rolls back and fails the sync down (records and entries unchanged).

Behavior shared with iOS:

- `createFieldlist` / `updateFieldlist` are ignored; `mergeMode` and `fieldlist` are read only by the 404 re-create; there is no conflict check yet.
- The 404 re-create sends the fields of `fieldlist` present in the record, a cleared field (JSON null) as an explicit null like any `CREATE` or `PATCH`.
- The 404 re-create is done only when it is clearly safe, otherwise the update is parked (with `lastError`) and the app decides. One predicate: the record is re-created only if it has no other entry that is `PARKED` (a dependant parked behind a failed entry included: the cached row holds the fields of edits that are not validated yet), no entry of the record, the one being replayed included, assigns the external id field (its value would be posted from the cached row before it is validated), and its cached external id matches the key of no older parked upsert of the same object (the repaired upsert would land on the re-created record and overwrite the newer edit). The key is compared in its canonical form on both sides (a cached number `1.0E-5` is the key `0.00001`); a value with no canonical key is not compared and the update is parked. The body takes, for a field the replayed entry changes, the value of the entry (already rewritten by the creates before it), else the cached one, mapped to the ids of the records created earlier in the run. The modification date field of the target is never sent (it is read-only), like in any `CREATE` or `PATCH`. A reference field that is not safe parks the update (nothing is left out or sent early), whether it is in the body or in the change of a later pending edit of the record (the row holds the fields of those edits, which would reach the server before they are validated): the value is a local id (record not created yet), the id of a record that has a parked entry or that a blocked destination of this run resolved to (compared in the 15 character form), or a server id while a destination lookup of a parked upsert is stale or inconclusive. A stop request is honored before the re-create `POST` (the entry stays pending, the sync ends `STOPPED`).
- An entry dropped by a sync down while its request is in flight (the server version won) is re-read when the answer comes: after a record-level answer (a permanent error, or a success) nothing is recorded, parked, rekeyed or removed for it, the record and the edits queued since stay as they are, and the replay goes on; the check is made in the same transaction as the write it guards. A failure that is recorded (attempt count, error, park) is written onto the entry as it is now, so a reference a sync down rekeyed meanwhile is kept. A transport error (for example HTTP 503) still fails the run, without recording the failure. Under the `STOP` policy a permanent error on an entry that was dropped meanwhile stops nothing: the replay goes on. A `POST` (a `CREATE`, or a re-create) that succeeds after that cannot be undone: the record it created stays on the server, not linked to any local row (a warning is logged). Under `LEAVE_IF_CHANGED`, a record is checked against the dirty rows by its own key and by the key of the row the save replaces (the one its `_soupEntryId` names, else the one the same typed lookup as the upsert finds: an incoming `42.0` is the stored `42` of an integer index). A dirty row is recognized by that row identity (its soup entry id), not by a key string, so a row whose JSON key and indexed key differ is still left alone; a dirty row without a value for the custom key is ignored by the key check. When the record carries the soup entry id of a row whose `Id` differs from the incoming one, and another row already holds the incoming `Id`, the save targets that other row (whatever the key of the target), so no two rows share an `Id`; the dirty check is made on that row. With `getIdsToSkip` overridden the identity check is not added: the override is the policy, compared on the incoming key only. The row a reply is applied to is checked against the record (its `Id` must be the entry's record id) inside the transaction, so a soup the app dropped and created again, whose first row took the same soup entry id, is not touched. When the save of a custom-key record is redirected to the row that holds its `Id` and another row holds the incoming key (found by the same typed lookup as the upsert, along a dotted path too), the key of that other row (stale: the server moved it) is removed, so that no two rows share the key; if that row has local changes (a dirty flag or a queued entry) it is never touched and the record is not saved (the queued entry must be for that row: same soup and record id; an entry of another record that merely mentions its id, such as a Contact whose `AccountId` is that Account, does not count), and the sync's max time stamp then stays below the skipped record so that a later re-sync fetches it again. The check also applies when the payload carries the soup entry id of the row that already has the record's `Id`. A row held under the other form of a Salesforce id (15 or 18 characters) is the same record (the same goes for the ids a queue rewrite or a re-create maps: a reference by 15 characters to a record re-created from its 18-character id is rewritten too): it is updated in place and its queued entries are dropped with it. An upsert parked before its request (for instance because its local row was evicted) still has its destination looked up, so later edits of the record that owns its key wait behind it. With a `getIdsToSkip` override, the Briefcase target compares the set with the incoming `Id` and with the incoming key. A row evicted, or a record soup removed, while its update is in flight is a record-level permanent error (`Record ... does not exist in ...`), not a silent drop or a failed run. A record whose incoming `Id` is held by a row that the lookup on the configured key of the target does not find is saved to the holder row too (even with no soup entry id in the payload).
- A sync down that replaces a local, not yet created record by its server version through a custom id field (for example an external id) drops the entries of that record and points the entries that reference it (`parentRef`, `changes`) to the server `Id`. With `LEAVE_IF_CHANGED`, a parent-children tree is skipped when any of its children has a dirty row, whatever parent that row points to now (a reparented child that is not sent yet).
- A plain `CREATE` or a 404 re-create is a `POST`: if the server commits it but the answer or the local commit is lost, a retry creates a second record. Set `externalIdFieldName` to a **Unique** External Id field with a stable value to make the CREATE an upsert.
- **In-flight race:** if a sync down saves a record while the replay is already sending an entry of that record, the entry's row is dropped but the request may already be on the wire. The server then holds the local edit, and the next sync down brings it back.
- **Interrupted `CREATE`:** a `CREATE` whose answer was lost is not dropped by sync down by its local id (never a server id) and is sent again on the next run, unless a sync down meanwhile replaced the local row through a custom id field: the entry is then dropped (see the sync down bullet above), and what depends on it follows the server record.
- **Cross-soup copies:** copies of the same server id in other soups are not rewritten by the 404 re-create; under `OVERWRITE` each gets its own re-create, which can create a duplicate.
- **`OVERWRITE` window:** an edit made between the page snapshot and its save is overwritten and its entries are dropped (the server wins, by design).
- **Crash between a send and its commit:** a crash after a successful send leaves the entry, which is replayed on the next run.
- There is no unpark, retry or discard API yet.
- Not covered yet: a write API that populates `parentRef`, per-field conflicts, batching, coalescing, `type: "queue"` in the JSON sync config, Cordova / React Native bridges.

### Callbacks

```kotlin
interface SyncUpdateCallback {
    fun onUpdate(sync: SyncState)
}

interface CleanResyncGhostsCallback {
    fun onSuccess(numRecords: Int)
    fun onError(e: Exception?)
}
```

### Exceptions

| Exception | When thrown |
|---|---|
| `MobileSyncException` | Base runtime exception |
| `SyncManagerStoppedException` | Sync submitted to a stopped/stopping manager |
| `ReSyncException.FailedToStart` | Coroutine `suspendReSync` — sync could not start |
| `ReSyncException.FailedToFinish` | Coroutine `suspendReSync` — sync ended in `FAILED`/`STOPPED` |
| `CleanResyncGhostsException.FailedToStart` | Coroutine ghost cleanup — could not start |
| `CleanResyncGhostsException.FailedToFinish` | Coroutine ghost cleanup — ended in error |

---

## SyncState

`com.salesforce.androidsdk.mobilesync.util.SyncState`

Persisted as entries in `syncs_soup` (indexed on `type`, `name`, `status`).

### Key Fields

| Field | Type | Notes |
|---|---|---|
| `id` | `Long` | SmartStore entry ID |
| `name` | `String?` | Optional stable identifier |
| `type` | `Type` | `syncDown` or `syncUp` |
| `target` | `SyncTarget` | Serialized as JSON |
| `options` | `SyncOptions` | Serialized as JSON |
| `soupName` | `String` | Target SmartStore soup |
| `status` | `Status?` | See below |
| `progress` | `Int` | 0–100 |
| `totalSize` | `Int` | −1 until known |
| `maxTimeStamp` | `Long` | Watermark for incremental sync (epoch ms) |
| `startTime` / `endTime` | `Long` | Epoch ms |
| `error` | `String?` | Last error message |

### Status Enum

`NEW` → `RUNNING` → `DONE`  
`RUNNING` → `FAILED` (exception)  
`RUNNING` → `STOPPED` (stop requested or app killed)  
`STOPPED` → `RUNNING` (via `reSync`)

### MergeMode Enum

`OVERWRITE` (default) — always push/pull regardless of local changes.  
`LEAVE_IF_CHANGED` — skip locally-dirty records on sync-down; skip server-newer records on sync-up.

### SmartStore Lifecycle

```kotlin
SyncState.setupSyncsSoupIfNeeded(store)     // called at SyncManager init
SyncState.cleanupSyncsSoupIfNeeded(store)   // called at SyncManager init; fixes RUNNING→STOPPED
```

---

## SyncOptions

`com.salesforce.androidsdk.mobilesync.util.SyncOptions`

```kotlin
class SyncOptions(val fieldlist: List<String>?, val mergeMode: MergeMode)
```

### Factory Methods

```kotlin
SyncOptions.optionsForSyncDown(mergeMode: MergeMode): SyncOptions   // fieldlist = null
SyncOptions.optionsForSyncUp(fieldlist: List<String>): SyncOptions  // OVERWRITE
SyncOptions.optionsForSyncUp(fieldlist: List<String>, mergeMode: MergeMode): SyncOptions
SyncOptions.fromJSON(options: JSONObject): SyncOptions
```

`fieldlist` on `SyncOptions` is the legacy location; `SyncUpTarget` now prefers `createFieldlist` and `updateFieldlist` on the target directly.

---

## Sync-Down Targets

### Target Class Hierarchy

```
SyncDownTarget (abstract)
├── SoqlSyncDownTarget
│   └── ParentChildrenSyncDownTarget
├── SoslSyncDownTarget
├── MruSyncDownTarget
├── RefreshSyncDownTarget
├── BriefcaseSyncDownTarget
├── LayoutSyncDownTarget
└── MetadataSyncDownTarget
```

All targets serialize themselves to JSON (including `androidImpl` = fully-qualified class name for custom targets). Deserialized via `SyncDownTarget.fromJSON(target: JSONObject)`.

---

### SoqlSyncDownTarget

```kotlin
SoqlSyncDownTarget(query: String)
SoqlSyncDownTarget(
    idFieldName: String?,
    modificationDateFieldName: String?,
    query: String,
    maxBatchSize: Int = DEFAULT_BATCH_SIZE
)
```

The query is auto-mutated at construction to ensure `Id`, `LastModifiedDate`, and an ORDER BY clause are present. `isSyncDownSortedByLatestModification` returns `true` when the ORDER BY is on `LastModifiedDate`, enabling mid-sync watermark updates.

**reSync filter (added automatically):**
```kotlin
SoqlSyncDownTarget.addFilterForReSync(query, modificationDateFieldName, maxTimeStamp): String
// prepends: LastModifiedDate > <ISO8601 timestamp>
```

---

### SoslSyncDownTarget

```kotlin
SoslSyncDownTarget(query: String)
```

One-shot — no pagination, no incremental timestamp. Ghost detection re-runs the full query.

---

### MruSyncDownTarget

```kotlin
MruSyncDownTarget(fieldlist: List<String>, objectType: String)
```

Fetches `/sobjects/<objectType>` describe for `recentItems` IDs, then runs `SELECT <fieldlist> FROM <objectType> WHERE Id IN (...)`. No incremental sync.

---

### RefreshSyncDownTarget

```kotlin
RefreshSyncDownTarget(fieldlist: List<String>, objectType: String, soupName: String)
RefreshSyncDownTarget(fieldlist, objectType, soupName, countIdsPerSoql: Int)  // max 500
```

Paginates through IDs already in the soup. First run fetches all; `reSync` fetches only records changed since the local max timestamp.

---

### BriefcaseSyncDownTarget

```kotlin
BriefcaseSyncDownTarget(infos: List<BriefcaseObjectInfo>)
BriefcaseSyncDownTarget(infos: List<BriefcaseObjectInfo>, countIdsPerRetrieve: Int)  // max 200
```

`BriefcaseObjectInfo` fields: `soupName`, `sobjectType`, `fieldlist`, `idFieldName`, `modificationDateFieldName`.

Uses `/connect/briefcase/priming-records` with relay-token pagination, then Collection Retrieve for full records. Routes records to different soups based on `attributes.type`. Ghost cleanup paginates the priming API without a timestamp filter. Under `LEAVE_IF_CHANGED` each record is checked against the dirty rows of its own object's soup, by that object's `idFieldName` (read along the dotted path), the same soup and field it is saved with. This holds for the default `getIdsToSkip`; an override is used as is, so one that returns `super.getIdsToSkip(...)` plus its own ids still includes the dirty keys of all soups, and a dirty Account with key K can cause a clean Contact with key K to be skipped.

---

### ParentChildrenSyncDownTarget

```kotlin
ParentChildrenSyncDownTarget(
    parentInfo: ParentInfo,
    parentFieldlist: List<String>,
    parentSoqlFilter: String?,
    childrenInfo: ChildrenInfo,
    childrenFieldlist: List<String>,
    relationshipType: RelationshipType   // LOOKUP or MASTER_DETAIL
)
```

`ParentInfo` fields: `sobjectType`, `soupName`, `idFieldName`, `modificationDateFieldName`, `externalIdFieldName`.

`ChildrenInfo` extends `ParentInfo` with: `sobjectTypePlural` (SOQL relationship name), `parentIdFieldName`.

Saves parents to the parent soup and children to the child soup within a single transaction. Ghost cleanup handles both soups.

---

### LayoutSyncDownTarget

```kotlin
LayoutSyncDownTarget(
    objectAPIName: String,
    formFactor: String,     // Large | Medium | Small
    layoutType: String,     // Compact | Full
    mode: String,           // Create | Edit | View
    recordTypeId: String?
)
```

Fetches `/ui-api/layout/<objectAPIName>`. Composite SmartStore key: `"<objectAPIName>-<formFactor>-<layoutType>-<mode>-<recordTypeId>"`. Ghost cleanup is a no-op.

---

### MetadataSyncDownTarget

```kotlin
MetadataSyncDownTarget(objectType: String)
```

Fetches `/sobjects/<objectType>/describe`. SmartStore key = `objectType`. Ghost cleanup is a no-op.

---

## Sync-Up Targets

### Target Class Hierarchy

```
SyncUpTarget (base)
├── BatchSyncUpTarget           (Composite Batch API; max 25/call)
│   └── CollectionSyncUpTarget  (Collections API; max 200/call) ← DEFAULT
├── ParentChildrenSyncUpTarget  (one parent-tree per Composite Batch call)
└── QueueSyncUpTarget           (replays the sync-up change queue, one request per entry; see "Local Write API and Sync-Up Queue")

AdvancedSyncUpTarget (interface) — implemented by the three advanced targets above (not `QueueSyncUpTarget`)
```

`CollectionSyncUpTarget` is the default when `androidImpl` is absent in the target JSON.

---

### SyncUpTarget (base)

```kotlin
SyncUpTarget(
    createFieldlist: List<String>? = null,
    updateFieldlist: List<String>? = null,
    idFieldName: String? = null,
    modificationDateFieldName: String? = null,
    externalIdFieldName: String? = null   // enables upsert
)
```

Standard server operations:

```kotlin
open fun createOnServer(syncManager, record, fieldlist): String?   // server ID or null
open fun updateOnServer(syncManager, record, fieldlist): Int       // HTTP status
open fun deleteOnServer(syncManager, record): Int                  // HTTP status
```

Conflict detection:

```kotlin
open fun isNewerThanServer(syncManager, record): Boolean
open fun areNewerThanServer(syncManager, records): MutableMap<String, Boolean>
```

Returns `true` (proceed with sync-up) when the local record is the same age or newer than the server record, when the local mod date is `null`, or when the record is locally created (no server counterpart).

---

### CollectionSyncUpTarget

Default target. Groups operations by type and sends via `/composite/sobjects`. Max batch size: 200.

Overrides `areNewerThanServer` to batch-fetch `LastModifiedDate` via Collection Retrieve (up to 200 records per call).

---

### BatchSyncUpTarget

```kotlin
BatchSyncUpTarget(createFieldlist, updateFieldlist, maxBatchSize: Int = 25)
```

Uses `/composite/batch`. Max batch size: 25 (Composite API sub-request limit).

---

### ParentChildrenSyncUpTarget

```kotlin
ParentChildrenSyncUpTarget(
    parentInfo: ParentInfo,
    parentCreateFieldlist, parentUpdateFieldlist,
    childrenInfo: ChildrenInfo,
    childrenCreateFieldlist, childrenUpdateFieldlist,
    relationshipType: RelationshipType
)
```

Max batch size: 1 (one parent + its children per Composite Batch call). Uses `@{refId.id}` reference substitution so child creates can reference a newly created parent's server ID in the same request.

`isNewerThanServer` checks the parent and all its children in one SOQL query.

---

### AdvancedSyncUpTarget Interface

```kotlin
interface AdvancedSyncUpTarget {
    val maxBatchSize: Int
    fun syncUpRecords(
        syncManager: SyncManager,
        records: List<JSONObject>,
        fieldlist: List<String>?,
        mergeMode: SyncState.MergeMode,
        syncSoupName: String
    )
}
```

---

## Layout and Metadata Sync

### LayoutSyncManager

```kotlin
LayoutSyncManager.getInstance(user: UserAccount?): LayoutSyncManager
LayoutSyncManager.getInstance(user: UserAccount?, communityId: String?): LayoutSyncManager

fun fetchLayout(
    objectAPIName: String,
    formFactor: String,
    layoutType: String,
    mode: String,
    recordTypeId: String?,
    syncMode: Constants.Mode,
    syncCallback: LayoutSyncCallback
)
```

Uses soup `sfdcLayouts`. `Constants.Mode`: `CACHE_ONLY`, `CACHE_FIRST`, `SERVER_FIRST`.

### MetadataSyncManager

```kotlin
MetadataSyncManager.getInstance(user: UserAccount?): MetadataSyncManager

fun fetchMetadata(
    objectType: String,
    mode: Constants.Mode,
    syncCallback: MetadataSyncCallback
)
```

Uses soup `sfdcMetadata`.

---

## SOQL and SOSL Builders

### SOQLBuilder

```kotlin
SOQLBuilder.getInstanceWithFields(fields: String): SOQLBuilder
SOQLBuilder.getInstanceWithFields(vararg fields: String?): SOQLBuilder
SOQLBuilder.getInstanceWithFields(fields: List<String>): SOQLBuilder
```

Chainable setters: `.from(from)`, `.where(where)`, `.with(with)`, `.groupBy(groupBy)`, `.having(having)`, `.orderBy(orderBy)`, `.limit(limit)`, `.offset(offset)`

Terminal methods: `.build()`, `.buildAndEncode()`, `.buildAndEncodeWithPath(path)`, `.buildWithPath(path)`

### SOQLMutator

Parses and modifies an existing SOQL string.

```kotlin
SOQLMutator(originalSoql: String)
```

Mutations: `.replaceSelectFields(fields)`, `.addSelectFields(fields)`, `.addWherePredicates(predicates)`, `.replaceOrderBy(fields)`

Queries: `.isSelectingField(field)`, `.hasOrderBy()`, `.isOrderingBy(fields)`

Output: `.asBuilder(): SOQLBuilder`

### SOSLBuilder

```kotlin
SOSLBuilder.getInstanceWithSearchTerm(searchTerm: String?): SOSLBuilder
```

Chainable: `.searchGroup(group)`, `.returning(SOSLReturningBuilder)`, `.divisionFilter(filter)`, `.dataCategory(category)`, `.limit(limit)`

Terminal: `.build()`, `.buildAndEncode()`, `.buildAndEncodeWithPath(path)`, `.buildWithPath(path)`

The search term is automatically escaped (special characters: `+ ^ ~ ' - [ ] { } ( ) & : !`).

### SOSLReturningBuilder

```kotlin
SOSLReturningBuilder.getInstanceWithObjectName(name: String): SOSLReturningBuilder
```

Chainable: `.fields(fields)`, `.where(where)`, `.orderBy(orderBy)`, `.limit(limit)`, `.withNetwork(networkId)`

---

## JSON-Driven Configuration

### SyncsConfig

```kotlin
SyncsConfig(context: Context, resourceId: Int)
SyncsConfig(context: Context, assetPath: String)

fun createSyncs(store: SmartStore)   // idempotent: skips existing named syncs
fun hasSyncs(): Boolean
```

### MobileSyncSDKManager

```kotlin
fun setupGlobalSyncsFromDefaultConfig()  // reads globalsyncs.json → global store
fun setupUserSyncsFromDefaultConfig()    // reads usersyncs.json → current user store
```

Call these from `SalesforceSDKManager.postLaunchAction` after login.

### JSON Format

```json
{
  "syncs": [
    {
      "syncType": "syncDown",
      "syncName": "myAccountsSync",
      "soupName": "accounts",
      "target": {
        "type": "soql",
        "query": "SELECT Id, Name, Phone FROM Account ORDER BY LastModifiedDate"
      },
      "options": { "mergeMode": "OVERWRITE" }
    },
    {
      "syncType": "syncUp",
      "syncName": "myAccountsUpSync",
      "soupName": "accounts",
      "target": { "type": "rest" },
      "options": {
        "fieldlist": ["Name", "Phone"],
        "mergeMode": "LEAVE_IF_CHANGED"
      }
    }
  ]
}
```

Target `type` values: `soql`, `sosl`, `mru`, `refresh`, `briefcase`, `parent_children`, `layout`, `metadata`, `custom`.

For `custom` targets, add `"androidImpl": "com.example.MyTarget"` — the class must extend `SyncDownTarget` or `SyncUpTarget` and have a `fromJSON` static method.

---

## Testing

MobileSync tests live in `libs/MobileSync/src/androidTest/`:

```bash
./gradlew :libs:MobileSync:connectedAndroidTest
```

Key test classes: `SyncManagerTest`, `SyncManagerTestCase`, `ParentChildrenSyncTest`, `BriefcaseSyncTest`.

The test suite uses a real SmartStore database; there is no mock of the SmartStore layer. REST calls are mocked via `MockRestClient`.
