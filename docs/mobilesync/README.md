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
- Apps that never call the write API only see an empty soup. Only a sync up with a `QueueSyncUpTarget` replays it, and a sync down reads it: a sync down drops the queued edits of the records it saves in `OVERWRITE`, and in `LEAVE_IF_CHANGED` for the rows it does not leave alone (see Sync down and the queue). Sync-up behavior is unchanged for everyone else.
- The name is not reserved: if the store already has a soup named `mobilesync_queue` whose index specs differ from the expected ones, setup assumes it is an older queue and alters it (re-indexes it). Do not use that name for an app soup (see Known Limitations).

#### Write calls

```kotlin
fun createLocal(soupName: String, record: JSONObject, parent: LocalParent? = null): JSONObject
fun updateLocal(soupName: String, id: String, changes: JSONObject): JSONObject
fun deleteLocal(soupName: String, id: String): JSONObject
```

- All three return the saved record (`deleteLocal` of an unsent record returns the removed record, see Deleting an unsent record).
- `createLocal` has `@JvmOverloads`: the 2-argument call, from Kotlin or Java, still works. `LocalParent` is a new public class.
- They throw `MobileSyncException` (nothing is written) on invalid input or failed writes.
- They block while holding the database lock, like other SmartStore calls, and do not require the manager to be accepting syncs.
- The record soup must exist and index `Id`. The dirty flags (`__local__`, `__locally_created__`, `__locally_updated__`, `__locally_deleted__`) should be indexed as strings or left unindexed; an integer index is not supported (SmartStore leaves a boolean NULL in an integer index, so the default `LEAVE_IF_CHANGED` check cannot see the flag). The default check recognizes a dirty row by its flags (`'true'` or `1`) whether they are indexed as strings or not. A sync down that overrides `getIdsToSkip` replaces that check (see Sync down and the queue).

| Call | Record write | Flags set | Queue entry |
|---|---|---|---|
| `createLocal` | Inserts the record (`attributes.type` required; `Id` absent or a local id, generated when absent; the input is not modified) | `__local__` and `__locally_created__` true, `__locally_updated__` and `__locally_deleted__` false | `kind` `CREATE`, `changes` = all non-internal fields |
| `updateLocal` | Merges `changes` into the stored record | `__local__` and `__locally_updated__` true; `__locally_created__` preserved | `kind` `UPDATE`, `changes` = the given fields only |
| `deleteLocal` | Keeps the record in its soup (soft delete), except an unsent record, which is removed (see Deleting an unsent record) | `__local__` and `__locally_deleted__` true; others unchanged | `kind` `DELETE`, no `changes` |

Rules:

- `changes` must not be empty and must not contain internal fields (`Id`, `attributes`, `_soup*`, the dirty flags, `__last_error__`, `__sync_id__`, `__display__`).
- `updateLocal` also rejects `LastModifiedDate` in `changes` (`MobileSyncException` "changes must not contain LastModifiedDate: the modification date is set by sync down", nothing written, not even a soup registration): the modification date is owned by sync down and is what the `LEAVE_IF_CHANGED` conflict check compares with the server's. If a target uses another `modificationDateFieldName`, the app must not write that field either (it cannot be detected here). `createLocal` is not affected: `CREATE` entries are exempt from the check, a later-run edit of the created record skips the retrieval only when the row has no baseline date, and an upsert onto a cached row keeps that row's baseline, so a later-run edit can conflict.
- To clear a field pass `JSONObject.NULL` (`put(key, null)` removes the key from a `JSONObject` instead).
- `updateLocal` and `deleteLocal` fail if the record is missing, already flagged deleted, or has no non-empty `attributes.type` (an entry without `sobjectType` could never be replayed). Nothing is written.
- `deleteLocal` flags the record and queues a DELETE. The record is removed when that DELETE is replayed. The exception is an unsent record (local id, queued `CREATE`), which is removed at once with its `parentRef` descendants (see Deleting an unsent record).
- `__display__` is neither written nor refreshed.
- Local ids are unique in the store (they are used as references between soups). `createLocal` rejects a caller-supplied id already used by a record of another soup or by a queue entry of another soup. Generated local ids go through the same check.
- A record soup must use either queue-based or flag-based sync up, never both. The write API sets the dirty flags that flag-based sync up reads, and a flag-based sync up does not read the queue.

#### Parent links

`createLocal(soupName, record, parent)` links a new record to a parent that is itself new or already synced, to any depth (a parent can have a parent, created in separate calls):

```kotlin
manager.createLocal("accounts", account)                                              // local id "local_a"
manager.createLocal("contacts", contact, LocalParent("accounts", "local_a", "AccountId"))
```

- The row and the `CREATE` `changes` get `referenceField = parent.id`; the entry gets `parentRef` = the id of the parent row (a local id, or a server id as stored). Replay sends the parent first, remaps both ids once it has a server id, and parks the record, its dependants and their later edits whenever the parent entry is parked (transitively, also in a later run). Retry and discard of the root act on the whole tree.
- The parent soup must exist and index `Id`; the parent row must exist and not be flagged deleted; a local parent must have a queued `CREATE`. `referenceField` must be a plain field name: not empty, not internal, not `LastModifiedDate`, no `_soup` prefix, no dot. If the record already holds a different value in `referenceField` the call fails; an absent, null or equal value is accepted. A record cannot be its own parent. A rejected call writes nothing.
- A custom modification date field (`modificationDateFieldName`) cannot be detected: the app must not use it as `referenceField`.
- Only `parentRef` links are followed: a record that holds the parent id in a lookup field set by hand, or an `UPDATE` of a server record that points to it, is not removed and keeps its queued entry (the reference is then remapped or fails like any other).

#### Deleting an unsent record

`deleteLocal` of a record that was never sent (local id, queued `CREATE` entry in any status, not `acceptedUnresolved`) removes it at once, whether or not it has descendants: the row, all its queue entries (any kind or status), and the rows and entries of its `parentRef` descendants (found through `parentRef` of `CREATE` entries, across soups) are deleted in one transaction. Nothing is sent and no `DELETE` entry is queued; the removed record is returned, and a second `deleteLocal` of it reports that it does not exist. This replaces the earlier behavior (flag the row and queue a `DELETE`, which the replay then sent to the server id after the `CREATE`).

- The existing checks run first (soup, missing or already deleted record, `attributes.type`). Rows of soups that no longer exist or no longer index `Id` are skipped. Local ids freed this way can be used again.
- `deleteLocal` falls back to flagging the row and queueing a `DELETE` when: the record has a server id; the record has no `CREATE` entry; the `CREATE` of the record or of one of its descendants is `acceptedUnresolved` (the server may already hold it); the `CREATE` request of the record or of one of its descendants is in flight, that is sent and not answered yet (the server may create it: the row is flagged and a `DELETE` is queued, which the replay remaps to the server id once the answer arrives, and sends in the next sync; the descendants are untouched, as is any other record of the tree that was not sent); or one of these local ids is used in several soups (legacy data).
- In flight is tracked in memory, per store. After a process death between the send and the answer nothing remains: a `deleteLocal` then removes the entry like for any unsent record, and the server may keep the record it created (the same window as an accepted `CREATE` whose answer was lost, but one that the app cannot see).
- The replay still handles a `DELETE` entry of a local id. Two sources remain: entries written before the upgrade, and records whose `CREATE` is `acceptedUnresolved`. Only in the second case can the `DELETE` be parked, behind the blocked `acceptedUnresolved` `CREATE` of the same record.
- Not removed: a record that holds the id only in a lookup field set by hand, or an `UPDATE` of a server record that points to it. Its entry stays queued with an id that no longer exists; the replay sends it and the server rejects it (parked like any permanent error).

#### Queue entries

An entry is `{sequence, soupName, recordId, sobjectType, kind, changes, status: "PENDING", attempts: 0}`.

| Field | Notes |
|---|---|
| `sequence` | Integer equal to the soup entry id of the entry (an AUTOINCREMENT column): unique, increasing in write order across all record soups, and never reused, even after the queue drains, so a sequence the app kept can not designate a newer entry. Order entries by it. (Entries written by older versions keep their sequence, which is lower than any new one) |
| `status` | `PENDING` or `PARKED` |
| `attempts`, `lastError` | Written by replay: the count and the error of the last failed attempt |
| `base` | Indexed, reserved. The write API does not write it yet |
| `parentRef` | Indexed. Written on a `CREATE` entry by `createLocal` with a `parent` (the id of the parent row as stored); never on an `UPDATE` or `DELETE`. Replay rewrites it to the server id and parks the entry while the parent is blocked |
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

**JSON sync config.** In `usersyncs.json` / `globalsyncs.json`, a sync up with `"target": {"type": "queue", ...}` creates a `QueueSyncUpTarget` (`syncType` stays `syncUp`). The target accepts `externalIdFieldName`, `onPermanentError` (`PARK` / `STOP`) and `maxAttempts`. `soupName` is optional and defaults to `SyncQueue.QUEUE_SOUP`. As for any config sync, an existing sync with the same name is left alone. The `androidImpl` key still works and takes precedence.

```json
{
  "syncs": [{
    "syncName": "queueSyncUp",
    "syncType": "syncUp",
    "options": {"mergeMode": "LEAVE_IF_CHANGED", "fieldlist": ["Name"]},
    "target": {"type": "queue", "onPermanentError": "PARK", "maxAttempts": 3}
  }]
}
```

#### Conflict check (`LEAVE_IF_CHANGED`)

Under `mergeMode` `LEAVE_IF_CHANGED`, before an `UPDATE` or `DELETE` of a server record is sent, the replay retrieves its modification date (`GET sobjects/<type>/<id>?fields=<modificationDateFieldName>`) and compares it with the one in the record soup, with the comparison of flag-based sync up: the entry is sent if the local date is at least the server date (or both records are deleted); otherwise it is a conflict. A record soup without a local modification date is not fetched: the entry is sent (a `DELETE` then relies on the usual 404 handling, which completes it locally).

- The check is done once per record per run, at its first `UPDATE` / `DELETE` entry. Later entries of the record are not checked (the previous send moved the server date).
- Not checked: `CREATE`, records of local ids, records created or re-created in the same run, and entries retried through `retryParkedEntries` (the app decided to send them). `OVERWRITE` never checks.
- `CREATE` entries are exempt from the check, but later edits of the created record are checked. A date the app put in a created record (`createLocal` allows it) is never used: when the `CREATE` (or upsert) succeeds, the row's modification date is replaced by the last sync-down date of the existing row if the upsert hit one, otherwise removed (the next edit then finds no local date and is sent without a check, until a sync down sets one).
- A conflict parks the entry and its dependants, even with `onPermanentError` = `STOP` (it is a decision for the app, not a failure), with `lastError` "Server record changed since the last sync down" (or "Server record was deleted" when the retrieve gets a 404 `NOT_FOUND` / `ENTITY_IS_DELETED`). `attempts` is incremented.
- A `DELETE` whose record is already gone on the server succeeds without a request.
- Other 4xx answers of the retrieve are record-level errors (handled by `onPermanentError`); 5xx, 401, 408, 429 or no answer fail the sync, the entry stays pending with `attempts` + 1. A 2xx answer without the date is a conflict, like in the flag-based check.
- Known limitation: a record edited again after a successful sync up, without a sync down in between, still holds the older server date locally, so its next `UPDATE` looks like a conflict. Run a sync down (which refreshes the date) before editing the record again.

Constructor (`@JvmOverloads`):

```kotlin
QueueSyncUpTarget(
    externalIdFieldName: String? = null,
    idFieldName: String? = null,
    modificationDateFieldName: String? = null,
    onPermanentError: QueueSyncUpTarget.PermanentErrorPolicy = PermanentErrorPolicy.PARK,
    maxAttempts: Int = 0,
    maxBatchSize: Int = 25
)
```

| Parameter | Notes |
|---|---|
| `externalIdFieldName` | Upsert key for CREATE entries; `null` means always a plain `POST` |
| `idFieldName` | Must be `Id` (or `null`). Any other value throws `IllegalArgumentException` (`requireIdField()`): the write API stores and looks up records under `Id` |
| `onPermanentError` | `PermanentErrorPolicy.PARK` (default) or `STOP` |
| `maxAttempts` | `0` (default) means never park on attempts. Negative throws `IllegalArgumentException` |
| `maxBatchSize` | Most entries sent in one Composite request (default `25`, clamped to `1...25`; `1` turns batching off). See Batching below |

JSON (`asJSON` / restored from JSON):

- Keys `onPermanentError` (the enum name), `maxAttempts` and `maxBatchSize` (optional). They are part of the target, not of `SyncOptions`.
- `createFieldlist` and `updateFieldlist` are dropped on load and never persisted: queue syncs send every changed field of the entry, except the configured modification date field of the target: `updateLocal` rejects `LastModifiedDate`, but cannot detect a custom `modificationDateFieldName`: a change to that field is queued, and the replay leaves it out (like any `CREATE` or `PATCH` of a sync up), so the entry clears without sending that value. A change containing `Id` is rejected by `updateLocal` before anything is written.
- Invalid persisted values fall back to the defaults with a warning in the log, so a sync always loads: an unknown policy, or a `maxBatchSize` that is not a number (a number out of `1...25` is clamped), or a `maxAttempts` that is negative, not a number, not integral or out of `Int` range. `Int`, `Long` and other integral numbers are accepted.

Android-specific behavior:

- A stop requested while a destination lookup is in flight ends the sync (`STOPPED`) before the write that follows it is sent.
- Only one queue replay runs at a time per store (a lock held for the whole run, taken before the queue is read), so two sync managers on the same store never send the same entry twice.
- Flagged records without a queue entry are never touched.

#### Temp-id remapping

When a `CREATE` of local id `L` returns server id `S`, one transaction (together with removing the replayed entry):

1. Rewrites the record in place by soup entry id (`Id` = `S`; the dirty flags are recomputed from the entries that remain for the record, so `__local__` stays true while any pending or parked entry is left for the record and is cleared only when none is, and `__locally_updated__` stays true only while an `UPDATE` is left among them: a `CREATE` followed by a `DELETE` leaves `__local__` true and `__locally_updated__` false until the `DELETE` is replayed). If a row with `Id` = `S` already exists (an upsert onto a stored record, or a sync down got there first), that duplicate row is removed: no second row is created.
2. Replaces `recordId` = `L` by `S` in the entries of **the same soup** only (pending and parked).
3. In the record soup rows (any soup) named by an entry that referenced `L`, replaces the **top-level** string fields exactly equal to `L` by `S` (never the id or modification date fields, nor `__` flags), in the same transaction; a missing soup, index or row is skipped, and a failed write rolls the whole transaction back, so the next run sends the `CREATE` again. For a plain `CREATE` that is a second `POST`, which can duplicate the record if the server accepted the first one; a `CREATE` with a stable, usable external id key is retried through the same `PATCH` upsert and does not duplicate. This runs only when `L` is a local id (not after a 404 re-create).
4. In entries of **any soup**, replaces `parentRef` and the **top-level** `changes` values that are exactly `L` (a lookup field to the new record). Nested values and substrings are not touched. Matching uses decoded values, so ids that need JSON escaping are remapped too. When the local id `L` is used by rows or entries of two or more soups (legacy data), the remap done by a sync down is skipped: it cannot tell which record a reference means.
5. Sets `plainCreate` on a pending `CREATE` whose external id field held exactly `L`, so it stays a plain `POST` and is not turned into an upsert on `S`. After a 404 re-create the replaced id is an old server id, which stays a valid upsert key: the external id field of a pending `CREATE` keeps that value (it is not rewritten in the entry nor mapped at send time), and the other fields holding the old id are rewritten.

The `(soupName, localId) -> serverId` map of the run is applied to later requests of the same run (ids are compared as exact strings); it is not persisted, because the rewrite above already persisted every completed `CREATE`. Local ids are unique store-wide, because references are rewritten across soups: `createLocal` rejects a caller-supplied id already used by a record or an entry of another soup.

#### Parked entries

A parked entry has `status` `PARKED` and is never replayed or counted in `totalSize`. Its dependants (later entries of the same record, entries that refer to it, upserts on the same external id, and any `UPDATE` that gives that external id to a record, alone or with other fields: the parked upsert would land on that record at the next run and overwrite what was sent to it before) are parked with it. A parked dependant makes only the entries queued **after it** wait: an earlier independent entry of the same record is still sent.

- Each entry carries `lastError`, `attempts`, `soupName`, `recordId` and `kind`.
- Inspect and act on parked entries with the `SyncManager` API:

| Call | Effect |
|---|---|
| `listParkedEntries(): List<JSONObject>` | The parked entries, in `sequence` order (copies of the queue entries) |
| `retryParkedEntries(sequences: List<Long>)` | Sets the entries and their parked dependants back to `PENDING`, `attempts` = 0 (`lastError` is kept until the next replay). The given entries get `skipConflictCheck` = true, so the next run sends them without the conflict check; the marker goes away with the entry |
| `discardParkedEntries(sequences: List<Long>)` | Removes the entries and all their dependants, sends nothing. The local record of a discarded `CREATE` is deleted; for the other kinds the record keeps its content and its flags and `__last_error__` are cleared once no entry of the record remains (a sync down brings the server version back) |

- A retry that lands while a queue sync is running is safe: an entry waiting behind a retried entry stays `PENDING` and is not sent in that run, so the next run sends them in order. An entry removed while its conflict check was in flight (for example by an `OVERWRITE` sync down) is not sent.
- Every sequence must be a parked entry: otherwise nothing is changed and a `MobileSyncException` is thrown. An empty list does nothing. Each call is one SmartStore transaction.
- Retry and discard find the dependants of an entry from the queue alone: entries of the same record, entries pointing to it (`parentRef`, top-level `changes` values). The upsert external-id rule of the run (upserts on the same external id) is not applied, because there is no target at hand.
- `QueueSyncUpTask` re-reads each entry just before sending it: an entry discarded after the run started is skipped.

#### Sync down and the queue

A sync down saves each page into the record soup and drops, in the same SmartStore transaction, the queue entries of the records it replaced (the server version wins).

- **`OVERWRITE`:** every record of the page is saved and its queued edits are dropped. An edit made between the page snapshot and its save is overwritten.
- **`LEAVE_IF_CHANGED`:** a record whose row is dirty is left alone, with its queue entries. The default check reads the dirty rows again inside the transaction that saves the page, so an edit made while the sync down runs (`updateLocal`) is never overwritten: either it committed first and the record is skipped, or it applies after the save and its entry survives. A row is dirty when its `__local__` flag is `'true'` or `1`; a queue entry alone does not protect a row. In a parent-children sync a whole tree is skipped when its parent or any of its children is dirty. In `BriefcaseSyncDownTarget` each record is checked against the dirty rows of its own object's soup.
- **Time stamp hold-back (`LEAVE_IF_CHANGED`):** records left alone are not fetched past: the `maxTimeStamp` stored by the run is the maximum of the fetched records, lowered to just before the oldest skipped record's modification date, but never below the run's start time stamp (the value the run began with). This applies to every target except `RefreshSyncDownTarget`, including targets with a bounded or descending query. A skipped record without a usable date holds the stored value at the run's start. For a `BriefcaseSyncDownTarget` the date is the target-level one, not the per-object field. For a parent-children tree the date is the earliest of the parent and its children. The next `reSync` therefore asks again for the skipped records, and saves them once they are clean (whether a bounded or descending query returns them again is up to the query, see Known Limitations). The capped `maxTimeStamp` is persisted on the sync state like any checkpoint; only the skip tracking that computes it is transient (local to the run, never stored on the sync state, nothing carried to the next run). After a stopped run, `reSync` subtracts 1 ms from the stored value to get the starting cursor of the next run; the final checkpoint of that run need not stay 1 ms below the previous run's value.
- **`getIdsToSkip` override:** an override of `SyncDownTarget.getIdsToSkip` (on a target of the app, or on a subclass of an SDK target) replaces the default check and is the whole policy of the app, as before the queue. It is called once per sync, after the first fetch and before the first save, with the sync's soup name (never when the merge mode is `OVERWRITE`). Its answer is used for every page: a record is skipped when the value of the target's id field in the incoming record is in the set. Dirty rows, queue entries and the children of a tree are not looked at, so an edit made after the hook was read is overwritten, and an override that returns fewer ids than the dirty ones relaxes the protection.
- **Custom savers:** an app that overrides the four-argument `saveRecordsToLocalStore` is called with no lock held (it may hand the save to another thread and wait for it), with the page already filtered. For that saver the check is not atomic with its save, as before the queue. SDK targets keep the single transaction.
- **Which entries are dropped:** those of the `Id` of the row the save replaces (see Known Limitations for custom id fields and local ids).
- A store without the `mobilesync_queue` soup is fine: a sync down saves its records and has nothing to drop.

#### Tests

```bash
./gradlew :libs:MobileSync:connectedAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest
```

Network-free classes: `QueueSyncUpTaskTest`, `QueueErrorPolicyTest`, `QueueConflictCheckTest`, `QueueInspectionTest`, `QueueSyncDownConsistencyTest` (package `com.salesforce.androidsdk.mobilesync.manager`) and `SyncQueueTest` (package `com.salesforce.androidsdk.mobilesync.util`). `QueueSyncUpOrgTest` needs org credentials in `shared/test/test_credentials.json`.

### Known Limitations

Android-specific:

- `QueueSyncUpTarget` rejects any `idFieldName` other than `Id`. The write API requires an indexed `Id` in the record soup. A custom `idFieldName` is supported only for records saved by sync down.
- `mobilesync_queue` and `syncs_soup` are not reserved: setup alters the indexes of an existing soup with one of these names if its schema differs, so an app must not own a soup with either name. Marker-based ownership for both soups is not implemented yet.
- The lookup remap in the record soups only reaches rows named by a queue entry that referenced the local id. A row whose lookup holds a local id without any queue entry pointing to it is not found. The remap done by a sync down for a custom id field (`remapReferences`) is unchanged.
- Sync-down time stamp hold-back (see Sync down and the queue) does not apply to `RefreshSyncDownTarget`.
- A held time stamp only helps if the next query can return the skipped record again, which is up to the query:
  - A query that bounds or reorders the result (`LIMIT`, descending order) may leave the record outside the next result window although the stored checkpoint was held back for it.
  - `BriefcaseSyncDownTarget` sends the held time stamp to the priming endpoint. When the priming stamp differs from the record's modification field, the endpoint can still exclude the skipped record. A skipped Briefcase record whose target-level modification date is missing holds the time stamp at the start of the run.
- Queue entries are keyed by the record's `Id`. A sync down whose target uses another `idFieldName` drops the entries of the `Id` of the row the save replaced (read before the save, along the dotted path of `idFieldName` like SmartStore's upsert; none for a new row), not the entries of the id field's value, which can belong to an unrelated row.
- A sync-down save whose SmartStore write returns `null` without an exception rolls back and fails the sync down (records and entries unchanged).

Behavior shared with iOS:

- `createFieldlist` / `updateFieldlist` are ignored; `mergeMode` is read by the conflict check and the 404 rule, `fieldlist` only by the 404 re-create.
- The conflict check compares the modification date of the record soup with the server one: a record edited again after a successful sync up, without a sync down in between, looks like a conflict.
- The 404 on an `UPDATE` re-creates the record only when it is clearly safe, otherwise the update is parked and the app decides. `LEAVE_IF_CHANGED` always parks, and `OVERWRITE` with an empty `fieldlist` parks. Otherwise, from one transaction of fresh reads: if the row or its soup is gone the entry gets the permanent error `Record <id> does not exist in <soup>`; if the entry is gone (a sync down dropped it) nothing is done; the record is re-created only if (1) the `UPDATE` is the record's only queue entry (pending or parked), (2) the target has no external id field, or the row's value for it is null or empty, and (3) no body value is an unsafe reference: a local id, the id of a record that has any queue entry (any soup, any status) or that is blocked in this run (compared by its first 15 characters, a false match only parks), or a server-id-like value while the run has an unresolved upsert destination. Otherwise the update is parked with the single error `404 on update: not re-created, the record has other queue entries, has an external id, or references a queued or unsent record`.
- The re-create body holds the fields of `fieldlist` present in the row, except `Id`, the target's id field, its modification date field (read-only, never sent), `attributes`, and the `__*` and `_soup*` fields. The change of the replayed entry wins over the row's value; string values go through the run's map of created ids (exact string match); a cleared field (JSON null) is sent as an explicit null. A stop request is honored before the re-create `POST` (the entry stays pending, the sync ends `STOPPED`).
- An entry dropped by a sync down while its request is in flight (the server version won) is re-read when the answer comes: after a record-level answer (a permanent error, or a success) nothing is recorded, parked, rekeyed or removed for it, the record and the edits queued since stay as they are, and the replay goes on; the check is made in the same transaction as the write it guards. A failure that is recorded (attempt count, error, park) is written onto the entry as it is now, so a reference a sync down rekeyed meanwhile is kept. A transport error (for example HTTP 503) still fails the run, without recording the failure. Under the `STOP` policy a permanent error on an entry that was dropped meanwhile stops nothing: the replay goes on. A `POST` (a `CREATE`, or a re-create) that succeeds after that cannot be undone: the record it created stays on the server, not linked to any local row (a warning is logged).
- Sync-down save of a record: the queue entries dropped with it are those of the `Id` of the row the save replaces (the row its `_soupEntryId` names, else the one the upsert finds); a row without an `Id` gives no key, so nothing is dropped. When the record carries a local id used in two or more soups, the id rewrite is skipped. The default `LEAVE_IF_CHANGED` check skips a record whose row is dirty (flags `'true'` or `1`); a queue entry alone does not protect a row, so a row with a queued `UPDATE` and a cleared `__local__` flag is overwritten and its entry dropped; a `getIdsToSkip` override is applied as is. A row evicted, or a record soup removed, while its update is in flight is a record-level permanent error (`Record ... does not exist in ...`), not a failed run. An upsert parked before its request still has its destination looked up, so later edits of the record that owns its key wait behind it.
- Ids are compared as exact strings in the sync-down save and in the replay maps; the first 15 characters are used only by the 404 re-create safety check and the dependency blocking, where a false match only parks.
- A sync down that replaces a local, not yet created record by its server version through a custom id field (for example an external id) drops the entries of that record and points the entries that reference it (`parentRef`, `changes`) to the server `Id`. With `LEAVE_IF_CHANGED`, a parent-children tree is skipped when any of its children has a dirty row (a `getIdsToSkip` override is applied as is, without that check).
- A plain `CREATE` or a 404 re-create is a `POST`: if the server commits it but the answer or the local commit is lost, a retry creates a second record. Set `externalIdFieldName` to a **Unique** External Id field with a stable value to make the CREATE an upsert.
- **In-flight race:** if a sync down saves a record while the replay is already sending an entry of that record, the entry's row is dropped but the request may already be on the wire. The server then holds the local edit, and the next sync down brings it back.
- **Interrupted `CREATE`:** a `CREATE` whose answer was lost is not dropped by sync down by its local id (never a server id) and is sent again on the next run, unless a sync down meanwhile replaced the local row through a custom id field: the entry is then dropped (see the sync down bullet above), and what depends on it follows the server record.
- **Cross-soup copies:** copies of the same server id in other soups are not rewritten by the 404 re-create; under `OVERWRITE` each gets its own re-create, which can create a duplicate.
- **`OVERWRITE` window:** an edit made between the page snapshot and its save is overwritten and its entries are dropped (the server wins, by design).
- **Crash between a send and its commit:** a crash after a successful send leaves the entry, which is replayed on the next run.
- Not covered yet: re-parenting an existing record, per-field conflicts, batching of upserts and of `OVERWRITE` updates, coalescing, Cordova / React Native bridges.

### Batching

Consecutive entries that do not depend on each other are sent in one Composite request (`allOrNone=false`, up to `maxBatchSize` sub-requests, in sequence order). An entry joins a batch only if it is `PENDING`, has no record-level problem, is not an upsert, is not the DELETE of a local id, is not an UPDATE under `OVERWRITE` (its 404 can trigger the re-create, which runs alone), and does not depend on a member: its record id, its `parentRef` and the ids in its `changes` differ from the record ids of the members. While the run holds blocks or upsert state, no new batch is built and entries are sent alone; a batch that was already built is not split (if one of its entries is parked by the conflict lookup, the others are still sent in one Composite request). A batch of one entry is a single request.

Each entry gets the outcome and the error policy of a single request, with two exceptions that come from deciding several entries before the first failure is known: (1) under `STOP`, a later `CREATE` already sent in the same Composite request can succeed and complete after an earlier entry fails, where a single replay would have left it unsent; (2) the conflict lookups run before any write, so a later entry can be parked by a conflict, or a DELETE of a record already deleted on the server completed locally, before an earlier write stops the run. After a failure, entries after the failing one are therefore not guaranteed to still be pending.

Under `LEAVE_IF_CHANGED`, the modification dates of the entries that need a conflict check are read in one Composite request of GETs (25 at most) before anything of the batch is written, so the checks see the server as it was before the writes of the batch. Each answer is handled with the rules of a single check, but all of them are decided before the first write (see the exceptions above). A failure of the whole lookup stops the sync before any write, and only the first entry that took part in it gets the attempt, and only if it still matches when it is re-read. If that entry was rewritten or removed in the meantime, nothing is charged or parked: the batch is abandoned and the replay restarts at the start of the batch (so a leading `CREATE` still goes first), and the run can finish normally.

The answer of each sub-request is persisted in sequence order, one transaction per entry, through the code of a single response (the answers of the whole request are persisted even after a failure, see the exceptions above). The first stopping outcome (a transport failure, or a rejection under `STOP`) is remembered, the other answers are still persisted (failed ones after it are left alone), then the sync fails. A failure of the whole request stops the sync and only the first entry of the batch gets the attempt. Before a batch is sent every member is read again: a removed one is dropped, a changed or parked one abandons the batch (nothing is sent, the replay resumes at its first entry).

A target subclass that overrides `createOnServer`, `updateOnServer` or `deleteOnServer` is not called for batched entries: set `maxBatchSize` to `1`.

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

Uses `/connect/briefcase/priming-records` with relay-token pagination, then Collection Retrieve for full records. Routes records to different soups based on `attributes.type`. Ghost cleanup paginates the priming API without a timestamp filter. Under `LEAVE_IF_CHANGED` each record is checked against the dirty rows of its own object's soup, by that object's `idFieldName`, the same soup and field it is saved with. With a `getIdsToSkip` override (read once per sync, after the first fetch) the set is compared with the incoming `Id` only and applied as is, so one that returns `super.getIdsToSkip(...)` plus its own ids still includes the dirty keys of all soups.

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

Saves parents to the parent soup and children to the child soup within a single transaction. Ghost cleanup handles both soups. Under `LEAVE_IF_CHANGED` a tree is skipped when its parent or any of its children is dirty (a `getIdsToSkip` override replaces that check, see Sync down and the queue).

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
