/*
 * Copyright (c) 2026-present, salesforce.com, inc.
 * All rights reserved.
 * Redistribution and use of this software in source and binary forms, with or
 * without modification, are permitted provided that the following conditions
 * are met:
 * - Redistributions of source code must retain the above copyright notice, this
 * list of conditions and the following disclaimer.
 * - Redistributions in binary form must reproduce the above copyright notice,
 * this list of conditions and the following disclaimer in the documentation
 * and/or other materials provided with the distribution.
 * - Neither the name of salesforce.com, inc. nor the names of its contributors
 * may be used to endorse or promote products derived from this software without
 * specific prior written permission of salesforce.com, inc.
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 */
package com.salesforce.androidsdk.mobilesync.manager

import com.salesforce.androidsdk.mobilesync.manager.SyncManager.MobileSyncException
import com.salesforce.androidsdk.mobilesync.manager.SyncManager.SyncUpdateCallback
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget.Outcome
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget.PermanentErrorPolicy
import com.salesforce.androidsdk.mobilesync.target.CompositeRequestHelper
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.util.Constants
import com.salesforce.androidsdk.mobilesync.util.MobileSyncLogger
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.smartstore.store.SmartStore
import com.salesforce.androidsdk.util.JSONObjectHelper
import com.salesforce.androidsdk.mobilesync.util.SyncState.MergeMode
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Task running a sync up whose target is a [QueueSyncUpTarget]: it replays the pending entries of the
 * sync-up change queue in `sequence` order (never reordered). Consecutive entries that do not depend on each other are
 * sent together in one Composite request (see [QueueSyncUpTarget.maxBatchSize]); every other entry is sent alone.
 *
 * - Success: the entry is removed. A CREATE gives the record its server id and the local id is
 *   replaced by the server id in the pending entries; an UPDATE cleans the record unless a later
 *   entry for it is pending; a DELETE removes the record.
 * - Permanent (record-level) error (HTTP 4xx, missing record, soup or type), as per
 *   [QueueSyncUpTarget.onPermanentError]:
 *   - `PARK` (default): the entry is parked (`status` PARKED, `lastError`, `attempts` + 1, and
 *     `__last_error__` on the record) together with its dependants (later entries of the record, of
 *     the same server id in another soup, referring to it, or upserting the same external id; their
 *     own `lastError` and `attempts` are left alone), and the sync goes on. Parked entries are never
 *     read nor sent, so a stale edit is never sent after a newer one. The entries of a parked record
 *     that are added later are parked when the replay reaches them.
 *   - `STOP`: `lastError`, `attempts` + 1, and the sync fails at that entry, which stays first in line.
 * - Conflict check (merge mode `LEAVE_IF_CHANGED`): before an UPDATE or DELETE of a server record is sent, the server
 *   modification date is compared with the one of the record soup (once per record per run; not for records created in
 *   the run, nor for entries retried through the inspection API). If the server record changed (or was deleted)
 *   since the last sync down, the entry is parked with its dependants, even under `STOP`.
 * - 404 (`NOT_FOUND`, `ENTITY_IS_DELETED`) on an UPDATE: under `OVERWRITE` the record is re-created from
 *   the record soup (fields of `fieldlist`), under `LEAVE_IF_CHANGED` it is a permanent error.
 * - Transport error (no response, 5xx, `REQUEST_LIMIT_EXCEEDED`): `attempts` + 1 on the entry, which
 *   stays first in line, and the sync fails. Running the sync again retries it.
 * - With [QueueSyncUpTarget.maxAttempts], an entry whose `attempts` reaches it is parked (with its
 *   dependants), whatever the error. A transport error still fails the sync.
 */
open class QueueSyncUpTask(syncManager: SyncManager, sync: SyncState, callback: SyncUpdateCallback?) :
    SyncTask(syncManager, sync, callback) {

    /** (soup name, local id) to server id of the records created during this run (not persisted) */
    private val idMap = HashMap<Pair<String, String>, String>()

    /** Local id to server id, for the references to records (any soup) found in `changes` */
    private val refMap = HashMap<String, String>()

    /**
     * What the blockers of this run block, so that the entries that depend on them wait. Every blocker (a parked
     * entry, a parked or deferred upsert and the destination it resolved to) records what it blocks under its own
     * entry id in [sources], and [blocks] is the union. A park decision does not trust the union: it re-reads which
     * sources are still parked (the app may have retried some of them meanwhile, see [liveDecision]).
     */
    private class Blocks {
        /** Records (soup name, id) with an entry rejected during this run: their later entries wait for the next run */
        val records = HashSet<Pair<String, String>>()

        /** (object type, id) of the blocked records: what an upsert lookup is compared with */
        val typedIds = HashSet<Pair<String, String>>()

        /**
         * (object type, lowercased external id value) of the blocked upsert CREATEs, which have no server id to
         * compare. Lowercased since an external id field may match case-insensitively (`Acme` and `ACME` are one
         * key): on a case-sensitive field this only defers a little more, never reorders writes.
         */
        val upserts = HashSet<Pair<String, String>>()

        /**
         * Object types whose later entries for a server id wait: an upsert CREATE was rejected and the
         * record it would land on could not be determined (inconclusive lookup)
         */
        val types = HashSet<String>()

        /** Ids of the blocked records (see [orderKey]), to also defer the entries that point to them */
        val ids = HashSet<String>()

        fun addAll(other: Blocks) {
            records.addAll(other.records)
            typedIds.addAll(other.typedIds)
            upserts.addAll(other.upserts)
            types.addAll(other.types)
            ids.addAll(other.ids)
        }
    }

    /** The union of the [sources] (swapped for a subset by [withBlocks]) */
    private var blocks = Blocks()

    /** What each blocker blocks, by soup entry id of the blocker */
    private val sources = LinkedHashMap<Long, Blocks>()

    /** Everything blocked in this run, whatever view [blocks] is swapped to: rebuilt from [sources] when one is dropped */
    private var all = blocks

    private fun mark(source: Long, add: Blocks.() -> Unit) {
        all.add()
        if (blocks !== all) blocks.add()
        if (source != -1L) sources.getOrPut(source) { Blocks() }.add()
    }

    /** Incremented each time blockers were dropped: a decision made over a swapped view of [blocks] is then stale */
    private var dropCount = 0

    /**
     * The app discarded a blocker (and possibly others with it, a discard removes the dependants too): what the
     * blockers that are gone blocked (external id key, record, destination) no longer blocks anything. Every cached
     * source is checked against one read of the queue, not only [entryId].
     */
    private fun dropSource(entryId: Long) {
        // One read, whatever the status: a blocker retried meanwhile still exists
        val present = HashSet(SyncQueue.existingEntryIds(store))
        present.remove(entryId) // read just now by the caller: gone
        val gone = sources.keys.filter { it !in present } + entryId
        if (!sources.keys.removeAll(gone.toSet())) return
        dropCount++
        val rebuilt = union(sources.keys)
        all.records.clear(); all.typedIds.clear(); all.upserts.clear(); all.types.clear(); all.ids.clear()
        all.addAll(rebuilt)
        val goneSet = gone.toSet()
        deferredUpserts.removeAll { it.first in goneSet }
        rejectedUpserts.removeAll(goneSet)
        staleUpserts.removeAll(goneSet)
    }

    private fun union(sourceIds: Collection<Long>): Blocks = Blocks().also { u -> sourceIds.forEach { id -> sources[id]?.let(u::addAll) } }

    private fun <T> withBlocks(subset: Blocks, block: () -> T): T {
        val saved = blocks
        blocks = subset
        try {
            return block()
        } finally {
            blocks = saved
        }
    }

    /** Destination lookups of this run, by (object type, external id value): each value is looked up once
     * as long as no write succeeded since (a write may move an external id, so the cache is cleared) */
    private val destinations = HashMap<Pair<String, String>, QueueSyncUpTarget.Destination>()

    /** Soup entry ids of the upsert CREATEs parked as dependants in this run, whose destination is still to resolve */
    private val parkedUpserts = HashSet<Long>()

    /**
     * (object type, id) of the server records whose conflict check is decided for this run: checked (or skipped by
     * a retry) at their first UPDATE / DELETE entry, or created / re-created by this run. Later entries of the record
     * skip the check: the send of the previous entry moved the server modification date.
     */
    private val checkedRecords = HashSet<Pair<String, String>>()

    /** Number of entries after the one being replayed (a destination lookup is useless when 0) */
    private var remaining = 0

    /** The deferred upsert CREATEs of this run (entry id to entry): their destination is looked up again after a write */
    private val deferredUpserts = ArrayList<Pair<Long, JSONObject>>()

    /** Entry ids of [deferredUpserts] whose destination may have changed since it was resolved (a write succeeded) */
    private val staleUpserts = HashSet<Long>()

    /** Entry ids of [deferredUpserts] that were rejected (their attempt is already counted) rather than deferred */
    private val rejectedUpserts = HashSet<Long>()

    private val store: SmartStore
        get() = syncManager.smartStore

    @Throws(Exception::class)
    override fun runSync() {
        // Reached after the stop check of SyncTask.run: a replay stopped before it starts does not report the queue as used
        syncManager.registerSyncQueueFeature()
        // One queue replay at a time per store, for the whole run (done, failed or stopped): a queue
        // sync of another sync manager on the same store waits here, then reads the fresh queue state
        lockFor(store).withLock { replayQueue(sync.target as QueueSyncUpTarget) }
    }

    @Throws(Exception::class)
    private fun replayQueue(target: QueueSyncUpTarget) {
        // Entries are read once; each one is read again right before it is replayed since replaying
        // a CREATE rewrites the entries that follow
        // Pending and parked entries come from one query: a retry of the app between two reads would hide an entry
        val (entryIds, parked) = SyncQueue.snapshot(store)
        afterQueueRead?.invoke()
        sync.totalSize = entryIds.size
        syncEntryCount = entryIds.size
        updateSync(sync, SyncState.Status.RUNNING, 0, callback)
        // Entries parked by an earlier run block what comes after them, like the ones parked in this run
        var parkedIndex = 0
        var i = 0
        while (i < entryIds.size) {
            val entryId = entryIds[i]
            // Entries the step covered (more than 1 for a batch)
            var covered = 1
            checkIfStopRequested()
            val entry = SyncQueue.readEntry(store, entryId)
            remaining = entryIds.size - i - 1
            if (entry != null) applyLaterBlocks(target, entry.optLong(SyncQueue.SEQUENCE))
            if (entry != null && staleUpserts.isNotEmpty()) refreshDeferredDestinations(target, entry)
            if (entry != null && entryId in parkedUpserts && entry.optString(SyncQueue.STATUS) == SyncQueue.Status.PARKED.name) {
                if (remaining > 0 && needsDestination(entry)) {
                    // Tracked like a deferred upsert: a later write may move its external id to another record
                    deferredUpserts.add(entryId to entry)
                    blockDestination(target, entryId, entry, counted = false)
                }
            } else if (entry != null && entry.optString(SyncQueue.STATUS) == SyncQueue.Status.PENDING.name) {
                // Only parked entries queued before this one can block it
                val sequence = entry.optLong(SyncQueue.SEQUENCE)
                while (parkedIndex < parked.size && parked[parkedIndex].optLong(SyncQueue.SEQUENCE) < sequence) {
                    val blocker = parked[parkedIndex++]
                    // The app may have retried or discarded it since the snapshot
                    val current = SyncQueue.readEntry(store, blocker.getLong(SmartStore.SOUP_ENTRY_ID))
                    if (current == null) continue
                    blockParked(target, blocker, remaining + 1)
                }
                // The lookups above took time: the app may have discarded this entry (with a blocker it depended on)
                fun reread() = SyncQueue.readEntry(store, entryId)?.takeIf { it.optString(SyncQueue.STATUS) == SyncQueue.Status.PENDING.name }
                val fresh = reread()
                if (fresh != null) {
                    val deferred = isDeferred(target, entryId, fresh)
                    val latest = reread()
                    if (latest != null) {
                        if (deferred) {
                            // Behind a blocker retried during the run: wait for the next run, which sends the blocker first
                            parkDependant(target, entryId, latest, park = liveDecision(target, entryId, latest))
                        } else {
                            val batched = if (target.maxBatchSize > 1 && holdsNoRunState()) {
                                replayBatch(target, entryIds, i, latest, parked, parkedIndex)
                            } else {
                                null
                            }
                            if (batched == null) replay(target, entryId, latest) else covered = batched
                        }
                    }
                }
            }
            // A batch that was abandoned (an entry changed before it was sent) resumes at its first entry
            if (covered == 0) continue
            val progress = (i + covered) * 100 / entryIds.size
            if (progress < 100) {
                updateSync(sync, SyncState.Status.RUNNING, progress, callback)
            }
            i += covered
        }
    }

    /**
     * True if the entry depends on a parked (blocked) entry and must be parked too (sending it first
     * would let a stale edit be overwritten by a newer one): an earlier entry of the same record, or
     * of the same server id in another soup, is parked, or the entry points to such a record
     * (`parentRef` or a top-level value of `changes`). An upsert CREATE is also a dependant when it
     * would land on such a record: same external id as a blocked upsert, or, after a lookup (only
     * while something is blocked), the id of a blocked record of its type.
     * A failing lookup fails the sync like any transport error; an inconclusive one makes the CREATE a dependant.
     */
    @Throws(Exception::class)
    private fun isDeferred(target: QueueSyncUpTarget, entryId: Long, entry: JSONObject): Boolean {
        if (blocks.records.isEmpty() && blocks.upserts.isEmpty()) return false
        if (isExempt(entry)) return false
        if (dependsOnBlocked(target, entry)) return true
        val sobjectType = entry.optString(SyncQueue.SOBJECT_TYPE)
        // An upsert can land on an existing record that has a blocked entry
        val externalId = if (entry.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name) target.entryUpsertExternalId(entry) else null
        if (externalId != null) {
            if (!lookupsAllowed && destinations[sobjectType to externalId] == null) return false
            val destination = resolveDestination(target, entryId, entry, sobjectType, externalId)
            return when (destination.kind) {
                QueueSyncUpTarget.DestinationKind.FOUND -> (sobjectType to orderKey(destination.id!!)) in blocks.typedIds
                QueueSyncUpTarget.DestinationKind.NOT_FOUND -> false
                else -> {
                    blocks.types.add(sobjectType)
                    true
                }
            }
        }
        return assignsBlockedUpsertKey(target, entry)
    }

    /**
     * An UPDATE that gives a blocked upsert's external id to its record cannot be sent, alone or with other fields: the
     * older upsert would land on that record at the next run and overwrite what was sent to it before (and the fields
     * sent with the key). Needs no request, so also applies when the dependants are parked.
     */
    private fun assignsBlockedUpsertKey(target: QueueSyncUpTarget, entry: JSONObject): Boolean {
        val changes = entry.optJSONObject(SyncQueue.CHANGES)
        if (entry.optString(SyncQueue.KIND) != SyncQueue.Kind.UPDATE.name || changes == null) return false
        val assigned = target.upsertExternalId(changes) ?: return false
        return (entry.optString(SyncQueue.SOBJECT_TYPE) to assigned.lowercase()) in blocks.upserts
    }

    private fun hasAcceptedUnresolvedCreate(soupName: String, recordId: String): Boolean =
        SyncQueue.entriesAfter(store, soupName, recordId, -1).any {
            it.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name && it.optBoolean(SyncQueue.ACCEPTED_UNRESOLVED)
        }

    /**
     * Deleting a record that never reached the server makes no call: nothing to order, and the entry
     * (which removes the record and all its entries) is never parked, not even as a dependant.
     */
    private fun isExempt(entry: JSONObject): Boolean {
        if (entry.optString(SyncQueue.KIND) != SyncQueue.Kind.DELETE.name) return false
        val soupName = entry.optString(SyncQueue.SOUP_NAME)
        val recordId = mapId(soupName, entry.optString(SyncQueue.RECORD_ID))
        if (!SyncTarget.isLocalId(recordId)) return false
        // Unless the server accepted an upsert of it that could not be resolved: the record may exist there
        return !((soupName to recordId) in blocks.records && hasAcceptedUnresolvedCreate(soupName, recordId))
    }

    /** The rules of [isDeferred] that need no request: record, server id, references and upsert key */
    private fun dependsOnBlocked(target: QueueSyncUpTarget, entry: JSONObject): Boolean {
        val soupName = entry.optString(SyncQueue.SOUP_NAME)
        val sobjectType = entry.optString(SyncQueue.SOBJECT_TYPE)
        val recordId = mapId(soupName, entry.optString(SyncQueue.RECORD_ID))
        val key = orderKey(recordId)
        if (SyncTarget.isLocalId(recordId)) {
            // Local ids are unique in the store: the soup tells nothing more
            if ((soupName to recordId) in blocks.records) return true
        } else {
            // A server record is one record whatever the soup that holds a copy of it
            if ((sobjectType to key) in blocks.typedIds || sobjectType in blocks.types) return true
            // An entry without a usable type cannot be matched on it: the id and the soup are what is left
            if ((soupName to recordId) in blocks.records || (sobjectType.isEmpty() && key in blocks.ids)) return true
        }
        if (orderKey(entry.optString(SyncQueue.PARENT_REF)) in blocks.ids) return true
        val changes = entry.optJSONObject(SyncQueue.CHANGES)
        if (changes != null && changes.keys().asSequence().any { (changes.opt(it) as? String)?.let(::orderKey) in blocks.ids }) return true
        if (entry.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name) {
            val externalId = target.entryUpsertExternalId(entry)
            if (externalId != null && (sobjectType to externalId.lowercase()) in blocks.upserts) return true
        }
        return false
    }

    /**
     * Parks an entry that depends on a parked one (status only: no send, no attempt, no error), and blocks what
     * depends on it. A parked upsert CREATE may land on an existing record: that destination is resolved
     * too, so that later entries for it are parked (unless nothing follows).
     */
    @Throws(Exception::class)
    private fun parkDependant(target: QueueSyncUpTarget, entryId: Long, entry: JSONObject, park: Boolean = true) {
        val soupName = entry.optString(SyncQueue.SOUP_NAME)
        block(target, soupName, mapId(soupName, entry.optString(SyncQueue.RECORD_ID)), entry)
        val lookup = needsDestination(entry) // not for a local record that is deleted since: the delete needs no network
        if (lookup && entry.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name && target.entryUpsertExternalId(entry) != null) {
            deferredUpserts.add(entryId to entry)
        }
        if (remaining > 0) blockDestination(target, entryId, entry, counted = false)
        if (!park) return // left pending: not sent in this run, the app has nothing to retry
        beforeParkWrite?.invoke()
        // Any lookup the decision needs is made here, outside the transaction (the blockers may have changed since
        // the first decision, and then it needs another one). The decision is false if the app made the entry wait.
        // (not even started if the app discarded the entry meanwhile; an error of the lookup of a discarded entry is dropped)
        fun isPending() = SyncQueue.readEntry(store, entryId)?.optString(SyncQueue.STATUS) == SyncQueue.Status.PENDING.name
        if (!isPending()) return
        val decided = try {
            liveDecision(target, entryId, entry)
        } catch (e: Exception) {
            if (SyncQueue.readEntry(store, entryId) == null) return
            throw e
        }
        if (!decided || !isPending()) return
        // The blockers and the entry are read again in the transaction that writes the status, since the app may
        // have retried a blocker (or the entry) meanwhile. No request is made while it is open: a lookup that is
        // still missing then (a blocker changed after the check above) leaves the entry pending.
        SyncQueue.inTransaction(store, SyncQueue.QUEUE_SOUP) {
            val current = SyncQueue.readEntry(store, entryId)
            if (current != null && current.optString(SyncQueue.STATUS) == SyncQueue.Status.PENDING.name &&
                liveDecision(target, entryId, entry, lookups = false)
            ) {
                entry.put(SyncQueue.STATUS, SyncQueue.Status.PARKED.name)
                // Only the status is written, into the row as it is now: a sync down may have rewritten its references
                // (remapped a local id) since the snapshot was read
                current.put(SyncQueue.STATUS, SyncQueue.Status.PARKED.name)
                updateOrThrow(SyncQueue.QUEUE_SOUP, current, entryId)
            }
        }
    }

    /**
     * Whether a deferred entry is parked (true) or left pending for the next run (false). The accumulated blockers
     * may be stale: the app can retry a parked blocker (or its upsert) at any time. The sources that are still
     * parked right now are re-read, and the entry is parked only if it depends on those; if it only depends on
     * sources that were retried (or removed) since, it waits as a pending entry, which blocks its own dependants in turn.
     */
    @Throws(Exception::class)
    private fun liveDecision(target: QueueSyncUpTarget, entryId: Long, entry: JSONObject, lookups: Boolean = true): Boolean {
        val parkedNow = SyncQueue.parkedEntryIds(store)
        val live = union(sources.keys.filter { it in parkedNow })
        val saved = lookupsAllowed
        lookupsAllowed = lookups
        try {
            // A lookup may find its source (and others with it) discarded: the swapped set is then stale, decide again
            // (the lookups made are cached or answered without a request)
            var drops: Int
            var result: Boolean
            var view = live
            do {
                drops = dropCount
                result = withBlocks(view) { isDeferred(target, entryId, entry) }
                if (dropCount != drops) {
                    val parkedAgain = SyncQueue.parkedEntryIds(store)
                    view = union(sources.keys.filter { it in parkedAgain })
                }
            } while (dropCount != drops)
            return result
        } finally {
            lookupsAllowed = saved
        }
    }

    /** False while a decision is made inside a transaction: a destination that is not looked up yet is not a blocker */
    private var lookupsAllowed = true

    /**
     * False for a parked upsert whose record was never created on the server and is deleted locally since: nothing
     * can land anywhere, and the delete (replayed without any request) must not depend on the network. Unless the server
     * accepted an upsert of it that could not be resolved (the record may exist there).
     */
    private fun needsDestination(entry: JSONObject): Boolean {
        val soupName = entry.optString(SyncQueue.SOUP_NAME)
        val recordId = mapId(soupName, entry.optString(SyncQueue.RECORD_ID))
        if (entry.optString(SyncQueue.KIND) != SyncQueue.Kind.CREATE.name || !SyncTarget.isLocalId(recordId)) return true
        if (hasAcceptedUnresolvedCreate(soupName, recordId)) return true
        return SyncQueue.findEntriesReferencing(store, recordId).none {
            it.optString(SyncQueue.SOUP_NAME) == soupName && it.optString(SyncQueue.RECORD_ID) == recordId &&
                it.optString(SyncQueue.KIND) == SyncQueue.Kind.DELETE.name
        }
    }

    /**
     * Blocks what depends on an entry parked by an earlier run ([later] entries follow it, the destination of
     * a parked upsert CREATE is only looked up when there is any).
     */
    @Throws(Exception::class)
    private fun blockParked(target: QueueSyncUpTarget, entry: JSONObject, later: Int) {
        val soupName = entry.optString(SyncQueue.SOUP_NAME)
        block(target, soupName, mapId(soupName, entry.optString(SyncQueue.RECORD_ID)), entry)
        if (later > 0 && needsDestination(entry)) {
            val entryId = entry.getLong(SmartStore.SOUP_ENTRY_ID)
            if (entry.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name && target.entryUpsertExternalId(entry) != null) {
                deferredUpserts.add(entryId to entry)
                rejectedUpserts.add(entryId) // its attempt was counted by the run that parked it
            }
            blockDestination(target, entryId, entry, counted = true)
        }
    }

    /**
     * Parks the pending entries queued after [root] that depend on it (the rules of [isDeferred] that need
     * no request), and those that depend on them in turn. Called in the transaction that parks the root.
     */
    @Throws(JSONException::class)
    private fun parkDependants(target: QueueSyncUpTarget, root: JSONObject) {
        // Only the blockers still parked now count (read inside this transaction, the root included)
        val live = union(SyncQueue.parkedEntryIds(store).filter { it in sources })
        for (candidate in SyncQueue.pendingEntriesAfter(store, root.getLong(SyncQueue.SEQUENCE))) {
            if (isExempt(candidate) || !withBlocks(live) { dependsOnBlocked(target, candidate) || assignsBlockedUpsertKey(target, candidate) }) continue
            val soupName = candidate.optString(SyncQueue.SOUP_NAME)
            val candidateId = candidate.getLong(SmartStore.SOUP_ENTRY_ID)
            // What the candidate blocks applies to the entries queued after it only: the candidates decide on
            // each other through [live], the run's blocks get it when the replay gets past it ([applyLaterBlocks]),
            // so that an earlier independent entry of the same record is still sent
            val own = Blocks().also { it.addBlock(target, soupName, mapId(soupName, candidate.optString(SyncQueue.RECORD_ID)), candidate) }
            addLaterBlock(LaterBlock(candidate.optLong(SyncQueue.SEQUENCE), candidateId))
            live.addAll(own)
            sources[candidateId]?.let(live::addAll)
            candidate.put(SyncQueue.STATUS, SyncQueue.Status.PARKED.name)
            updateOrThrow(SyncQueue.QUEUE_SOUP, candidate, candidateId)
            // Its destination (an upsert may land on an existing record) is resolved when the replay reaches it
            if (target.entryUpsertExternalId(candidate) != null && candidate.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name) {
                parkedUpserts.add(candidateId)
            }
        }
    }

    /** What a dependant parked ahead of the replay blocks, from its [sequence] on */
    private class LaterBlock(val sequence: Long, val entryId: Long)

    /** The dependants parked ahead of the replay (by [parkDependants]), in sequence order */
    private val laterBlocks = ArrayList<LaterBlock>()

    /** Several roots parking in turn do not queue their dependants in sequence order: the list is kept sorted */
    private fun addLaterBlock(later: LaterBlock) {
        val index = laterBlocks.indexOfFirst { it.sequence > later.sequence }
        if (index < 0) laterBlocks.add(later) else laterBlocks.add(index, later)
    }

    /** The replay is at [sequence]: the blocks of the dependants parked before it now apply (unless the app discarded them) */
    private fun applyLaterBlocks(target: QueueSyncUpTarget, sequence: Long) {
        while (laterBlocks.isNotEmpty() && laterBlocks.first().sequence < sequence) {
            val later = laterBlocks.removeAt(0)
            // The row as it is now: an earlier CREATE of the run may have remapped its record id
            val current = SyncQueue.readEntry(store, later.entryId) ?: continue
            val soupName = current.optString(SyncQueue.SOUP_NAME)
            val recordId = mapId(soupName, current.optString(SyncQueue.RECORD_ID))
            mark(later.entryId) { addBlock(target, soupName, recordId, current) }
        }
    }

    private fun Blocks.addBlock(target: QueueSyncUpTarget, soupName: String, recordId: String, entry: JSONObject) {
        val sobjectType = entry.optString(SyncQueue.SOBJECT_TYPE)
        if (entry.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name) {
            target.entryUpsertExternalId(entry)?.let { upserts.add(sobjectType to it.lowercase()) }
        }
        if (recordId.isNotEmpty()) {
            typedIds.add(sobjectType to orderKey(recordId))
            records.add(soupName to recordId)
            ids.add(orderKey(recordId))
        }
    }

    private fun block(target: QueueSyncUpTarget, soupName: String, recordId: String, entry: JSONObject) {
        mark(entry.optLong(SmartStore.SOUP_ENTRY_ID, -1L)) { addBlock(target, soupName, recordId, entry) }
    }

    @Throws(Exception::class)
    private fun replay(target: QueueSyncUpTarget, entryId: Long, entry: JSONObject) {
        val soupName = entry.optString(SyncQueue.SOUP_NAME)
        val recordId = mapId(soupName, entry.optString(SyncQueue.RECORD_ID))
        val sobjectType = entry.optString(SyncQueue.SOBJECT_TYPE)
        val kind = SyncQueue.Kind.entries.firstOrNull { it.name == entry.optString(SyncQueue.KIND) }
        val changes = entry.optJSONObject(SyncQueue.CHANGES)?.let {
            mapChanges(it, target.externalIdFieldName.takeIf { kind == SyncQueue.Kind.CREATE })
        }

        // Problems with the entry or its record are record-level errors
        val recordEntryId = findRecordEntryId(target, soupName, recordId)
        val problem = entryProblem(target, entry, kind, soupName, recordId, sobjectType, recordEntryId)
        if (problem != null || kind == null) {
            permanentError(target, entryId, entry, soupName, recordId, recordEntryId, problem ?: "Invalid queue entry", sent = false)
            return
        }

        val decision = conflictCheck(target, entryId, entry, kind, soupName, recordId, sobjectType, recordEntryId)
        if (decision == CheckDecision.HANDLED) return

        // A CREATE is marked in flight before it is sent, so that deleteLocal does not drop its entry while the server may
        // create the record. False: the entry was discarded since it was read, nothing to send
        val rawRecordId = entry.optString(SyncQueue.RECORD_ID)
        val inFlight = kind == SyncQueue.Kind.CREATE && decision == CheckDecision.SEND
        if (inFlight) beforeInFlightMark?.invoke()
        if (inFlight && !SyncQueue.markInFlight(store, entryId, soupName, rawRecordId)) return
        // Cleared as soon as the outcome is persisted (before any follow-up lookup); the finally is the safety net
        val release = { if (inFlight) SyncQueue.clearInFlight(store, soupName, rawRecordId) }
        try {
            // A record that was never sent cannot exist on the server: nothing to delete there
            val result = if (kind == SyncQueue.Kind.DELETE && SyncTarget.isLocalId(recordId)) {
                QueueSyncUpTarget.ReplayResult(Outcome.SUCCESS, serverChanged = false)
            } else if (decision == CheckDecision.ALREADY_DELETED) {
                // The check found the record already gone: the DELETE is done
                QueueSyncUpTarget.ReplayResult(Outcome.SUCCESS, serverChanged = false)
            } else try {
                target.replay(syncManager, kind, sobjectType, recordId, changes, target.isPlainCreate(entry))
            } catch (e: Exception) {
                // No usable answer (IOException, unparseable body, missing id...): the sync fails
                recordFailure(target, entryId, entry, e.message ?: e.toString())
                throw e
            }
            applyResult(target, entryId, entry, kind, soupName, recordId, sobjectType, recordEntryId, result, release)
        } finally {
            release()
        }
    }

    // region Batched replay

    /** An entry of a batch, with what it was built with */
    private class Member(
        val index: Int,
        val entryId: Long,
        val entry: JSONObject,
        val kind: SyncQueue.Kind,
        val soupName: String,
        val recordId: String,
        val sobjectType: String,
        val changes: JSONObject?,
        val recordEntryId: Long
    ) {
        /** Ids (see [orderKey]) of the other records the entry points to: `parentRef` and the string values of `changes` */
        var refs: Set<String> = emptySet()
    }

    /** True if the run holds no state of any kind: blocks, later blocks and everything about upserts */
    private fun holdsNoRunState(): Boolean =
        sources.isEmpty() && laterBlocks.isEmpty() && deferredUpserts.isEmpty() && parkedUpserts.isEmpty() &&
            rejectedUpserts.isEmpty() && staleUpserts.isEmpty() && all.isEmpty() && blocks.isEmpty()

    private fun Blocks.isEmpty() = records.isEmpty() && typedIds.isEmpty() && upserts.isEmpty() && types.isEmpty() && ids.isEmpty()

    /** The entry as a member of a batch, or null if it is not eligible (reads only, no side effect) */
    private fun memberOf(target: QueueSyncUpTarget, index: Int, entryId: Long, entry: JSONObject): Member? {
        if (entry.optString(SyncQueue.STATUS) != SyncQueue.Status.PENDING.name) return null
        val kind = SyncQueue.Kind.entries.firstOrNull { it.name == entry.optString(SyncQueue.KIND) } ?: return null
        if (kind == SyncQueue.Kind.UPDATE && sync.mergeMode == MergeMode.OVERWRITE) return null
        val soupName = entry.optString(SyncQueue.SOUP_NAME)
        val recordId = mapId(soupName, entry.optString(SyncQueue.RECORD_ID))
        val sobjectType = entry.optString(SyncQueue.SOBJECT_TYPE)
        // A local id is only known to the server once its CREATE is sent: an UPDATE or DELETE of one goes alone
        if (kind != SyncQueue.Kind.CREATE && SyncTarget.isLocalId(recordId)) return null
        val changes = entry.optJSONObject(SyncQueue.CHANGES)?.let {
            mapChanges(it, target.externalIdFieldName.takeIf { kind == SyncQueue.Kind.CREATE })
        }
        val recordEntryId = findRecordEntryId(target, soupName, recordId)
        if (entryProblem(target, entry, kind, soupName, recordId, sobjectType, recordEntryId) != null) return null
        if (kind == SyncQueue.Kind.CREATE && target.entryUpsertExternalId(entry) != null) return null
        val refs = HashSet<String>()
        entry.optString(SyncQueue.PARENT_REF).takeIf { it.isNotEmpty() }?.let { refs.add(orderKey(mapRef(it))) }
        changes?.let { c -> c.keys().asSequence().forEach { key -> (c.opt(key) as? String)?.takeIf { it.isNotEmpty() }?.let { refs.add(orderKey(it)) } } }
        // An entry that points to its own record is not understood well enough to be sent with others
        if (orderKey(recordId) in refs) return null
        return Member(index, entryId, entry, kind, soupName, recordId, sobjectType, changes, recordEntryId).also { it.refs = refs }
    }

    /**
     * Sends the entry at [start] together with the entries that follow it and do not depend on it (or on each other),
     * in one Composite request. Returns null when no batch is built (the caller sends the entry alone), otherwise the
     * number of entries covered from [start] (the entries removed in the span included), 0 when the batch was abandoned
     * because an entry changed before it was sent (nothing was sent: the replay resumes at [start]).
     */
    @Throws(Exception::class)
    private fun replayBatch(
        target: QueueSyncUpTarget,
        entryIds: List<Long>,
        start: Int,
        first: JSONObject,
        parked: List<JSONObject>,
        parkedIndex: Int
    ): Int? {
        val firstMember = memberOf(target, start, entryIds[start], first) ?: return null
        val members = arrayListOf(firstMember)
        val recordKeys = hashSetOf(orderKey(firstMember.recordId))
        val refKeys = HashSet(firstMember.refs)
        var j = start + 1
        var end = start + 1
        while (j < entryIds.size && members.size < target.maxBatchSize) {
            val candidate = SyncQueue.readEntry(store, entryIds[j])
            if (candidate == null) { // removed since the start of the run: skipped, and covered by the batch
                j++
                end = j
                continue
            }
            // A parked entry ends the batch, and so does one that was parked before the candidate (it blocks it)
            if (candidate.optString(SyncQueue.STATUS) != SyncQueue.Status.PENDING.name) break
            if (parkedIndex < parked.size && parked[parkedIndex].optLong(SyncQueue.SEQUENCE) < candidate.optLong(SyncQueue.SEQUENCE)) break
            val member = memberOf(target, j, entryIds[j], candidate) ?: break
            val key = orderKey(member.recordId)
            if (key in recordKeys || key in refKeys || member.refs.any { it in recordKeys }) break
            members.add(member)
            recordKeys.add(key)
            refKeys.addAll(member.refs)
            j++
            end = j
        }
        if (members.size < 2) return null
        val covered = end - start
        afterBatchBuilt?.invoke()

        // The decisions made for this batch, discarded if the batch is abandoned
        val checkedBefore = HashSet(checkedRecords)
        val registered = ArrayList<Member>()
        fun clearRegistrations() {
            registered.forEach { SyncQueue.clearInFlight(store, it.soupName, it.entry.optString(SyncQueue.RECORD_ID)) }
            registered.clear()
        }
        fun abandon(): Int {
            clearRegistrations()
            checkedRecords.retainAll(checkedBefore)
            return 0
        }
        try {
            // All the lookups come before any write
            val survivors = lookUp(target, members) ?: return abandon()
            if (survivors.isEmpty()) return covered
            if (survivors.size == 1) return singleSurvivor(target, survivors[0], covered) ?: abandon()

            // Dispatch boundary: the CREATEs are registered as in flight, then every member is read again in one read
            val sendable = ArrayList<Member>()
            for (m in survivors) {
                if (m.kind == SyncQueue.Kind.CREATE) {
                    beforeInFlightMark?.invoke()
                    if (SyncQueue.markInFlight(store, m.entryId, m.soupName, m.entry.optString(SyncQueue.RECORD_ID))) {
                        registered.add(m)
                    } else if (SyncQueue.readEntry(store, m.entryId) != null) {
                        return abandon() // no longer pending
                    } else {
                        continue // removed
                    }
                }
                sendable.add(m)
            }
            val rows = HashMap<Long, JSONObject>()
            val read = store.retrieve(SyncQueue.QUEUE_SOUP, *sendable.map { it.entryId }.toTypedArray())
            for (k in 0 until read.length()) read.optJSONObject(k)?.let { rows[it.optLong(SmartStore.SOUP_ENTRY_ID)] = it }
            val current = ArrayList<Pair<Member, JSONObject>>()
            for (m in sendable) {
                val row = rows[m.entryId] ?: continue // removed: dropped
                if (!sameEntry(row, m.entry)) return abandon()
                current.add(m to row)
            }
            // Registrations of the members that were dropped are not needed
            registered.filter { r -> current.none { it.first === r } }.forEach {
                SyncQueue.clearInFlight(store, it.soupName, it.entry.optString(SyncQueue.RECORD_ID))
                registered.remove(it)
            }
            if (current.size < 2) {
                clearRegistrations()
                current.firstOrNull()?.let { (m, row) -> remaining = entryIds.size - m.index - 1; replay(target, m.entryId, row) }
                return covered
            }
            sendAndPersist(target, entryIds.size, current, registered)
            return covered
        } finally {
            clearRegistrations()
        }
    }

    /** True if the entry is still what the batch was built with */
    private fun sameEntry(row: JSONObject, built: JSONObject): Boolean =
        row.optString(SyncQueue.STATUS) == SyncQueue.Status.PENDING.name &&
            row.optString(SyncQueue.KIND) == built.optString(SyncQueue.KIND) &&
            row.optString(SyncQueue.RECORD_ID) == built.optString(SyncQueue.RECORD_ID) &&
            row.optString(SyncQueue.PARENT_REF) == built.optString(SyncQueue.PARENT_REF) &&
            row.optJSONObject(SyncQueue.CHANGES)?.toString() == built.optJSONObject(SyncQueue.CHANGES)?.toString()

    /**
     * The one entry left of a batch is sent alone (its conflict check is decided: no second lookup), provided it is
     * still what the batch was built with. Returns null if it was rewritten or parked meanwhile: the decisions are stale.
     */
    @Throws(Exception::class)
    private fun singleSurvivor(target: QueueSyncUpTarget, m: Member, covered: Int): Int? {
        val row = SyncQueue.readEntry(store, m.entryId) ?: return covered // removed
        if (!sameEntry(row, m.entry)) return null
        remaining = syncEntryCount - m.index - 1
        replay(target, m.entryId, row)
        return covered
    }

    /** The reference id of a member in a Composite request: letter-prefixed (the ones of the record based targets are ids) */
    private fun referenceId(m: Member) = "e${m.entryId}"

    private var syncEntryCount = 0

    /** Set when a lookup outcome found its entry rewritten in the saving transaction: nothing was written */
    private var staleOutcome = false

    /**
     * The conflict checks of the batch (`LEAVE_IF_CHANGED`): the modification dates of the records that need one come
     * from Composite requests of 25 lookups at most, and every outcome is handled as for a single check. Returns the
     * members that are still to be sent, or null if a member was rewritten or parked while the requests were in flight
     * (no outcome of its lookup is applied: the batch is rebuilt and checked again). A stopping outcome throws: nothing
     * was written.
     */
    @Throws(Exception::class)
    private fun lookUp(target: QueueSyncUpTarget, members: List<Member>): List<Member>? {
        val needers = ArrayList<Pair<Member, String>>()
        for (m in members) {
            conflictLookupDate(target, m.entry, m.kind, m.soupName, m.recordId, m.sobjectType, m.recordEntryId)?.let { needers.add(m to it) }
        }
        val answers = HashMap<String, CompositeRequestHelper.RawSubResponse>()
        for (chunk in needers.chunked(QueueSyncUpTarget.MAX_BATCH_SIZE)) {
            try {
                answers.putAll(
                    CompositeRequestHelper.sendRawCompositeBatch(
                        syncManager, false,
                        chunk.map { (m, _) -> referenceId(m) to target.conflictLookupRequest(syncManager, m.sobjectType, m.recordId) }
                    )
                )
            } catch (e: Exception) {
                // Only the first entry that took part in the lookup is blamed, and only if it is still what the batch was
                // built with: otherwise no attempt is charged, nothing is parked and the replay restarts at the entry
                val blamed = chunk[0].first
                val current = SyncQueue.readEntry(store, blamed.entryId)
                if (current == null || !sameEntry(current, blamed.entry)) return null
                recordFailure(target, blamed.entryId, blamed.entry, e.message ?: e.toString())
                throw e
            }
        }
        // The sync may have been stopped while the requests were in flight: do not go on to the writes
        checkIfStopRequested()
        val dropped = HashSet<Long>()
        for ((m, localDate) in needers) {
            // Removed meanwhile: dropped. Rewritten or parked: the decisions made for the batch are stale
            val row = SyncQueue.readEntry(store, m.entryId)
            if (row == null) {
                dropped.add(m.entryId)
                continue
            }
            if (!sameEntry(row, m.entry)) return null
            remaining = syncEntryCount - m.index - 1
            val answer = answers[referenceId(m)]
            val check = if (answer == null) {
                QueueSyncUpTarget.ConflictResult(Outcome.TRANSPORT_ERROR, error = "No answer to the lookup of the modification date")
            } else {
                target.conflictResult(answer.statusCode, answer.body, localDate, m.kind == SyncQueue.Kind.DELETE)
            }
            checkedRecords.add(m.sobjectType to orderKey(m.recordId))
            beforeLookupOutcomeWrite?.invoke()
            // The outcome is saved only if the entry is still what the batch was built with when the transaction runs
            staleOutcome = false
            when (conflictVerdict(target, m.entryId, m.entry, m.kind, m.soupName, m.recordId, m.sobjectType, m.recordEntryId, check, m.entry)) {
                CheckDecision.SEND -> {}
                CheckDecision.HANDLED -> dropped.add(m.entryId)
                CheckDecision.ALREADY_DELETED -> {
                    dropped.add(m.entryId)
                    onSuccess(target, m.entryId, m.entry, m.kind, m.soupName, m.recordId, m.recordEntryId, null, m.entry)
                }
            }
            if (staleOutcome) {
                staleOutcome = false // consumed here: never left set for later saves
                return null
            }
        }
        return members.filter { it.entryId !in dropped }
    }

    /**
     * Sends the members in one Composite request and persists every sub-response in sequence order, each in its own
     * transaction. The first stopping outcome is remembered and thrown only once every outcome is persisted: the
     * failed sub-responses after it are left alone, the successes are persisted (the server applied them).
     */
    @Throws(Exception::class)
    private fun sendAndPersist(
        target: QueueSyncUpTarget,
        total: Int,
        current: List<Pair<Member, JSONObject>>,
        registered: MutableList<Member>
    ) {
        val firstMember = current[0].first
        val answers = try {
            CompositeRequestHelper.sendRawCompositeBatch(
                syncManager, false,
                current.map { (m, row) ->
                    referenceId(m) to target.batchRequest(syncManager, m.kind, m.sobjectType, m.recordId, m.changes, target.isPlainCreate(row))
                }
            )
        } catch (e: Exception) {
            // No usable answer: the sync fails, only the first entry gets the attempt
            recordFailure(target, firstMember.entryId, current[0].second, e.message ?: e.toString())
            throw e
        }
        var stop: Exception? = null
        for ((m, row) in current) {
            val answer = answers[referenceId(m)]
            val result = if (answer == null) {
                QueueSyncUpTarget.ReplayResult(Outcome.TRANSPORT_ERROR, error = "No answer for the entry in the batch")
            } else {
                target.batchResult(m.kind, answer.statusCode, answer.body)
            }
            // Freed as soon as the outcome is persisted, like for a single send (the caller's finally is the safety net)
            fun release() {
                if (m.kind == SyncQueue.Kind.CREATE && registered.remove(m)) {
                    SyncQueue.clearInFlight(store, m.soupName, m.entry.optString(SyncQueue.RECORD_ID))
                }
            }
            if (stop != null && result.outcome != Outcome.SUCCESS) {
                // Not counted as an attempt, but a create the server accepted must be remembered: its record may exist there
                if (result.accepted) {
                    try {
                        persistAcceptance(m.entryId, row, result.error ?: "Unknown error")
                    } catch (e: Exception) {
                        // The successes after it must still be persisted: the sync already fails with the first stop
                        MobileSyncLogger.w(TAG, "Could not remember the accepted create of queue entry ${m.entryId}: ${e.javaClass.simpleName}")
                    }
                }
                release()
                continue
            }
            remaining = total - m.index - 1
            try {
                applyResult(
                    target, m.entryId, row, m.kind, m.soupName, m.recordId, m.sobjectType, m.recordEntryId, result,
                    release = ::release
                )
            } catch (e: Exception) {
                if (stop == null) stop = e
            } finally {
                release()
            }
        }
        // Registrations are cleared by the caller, once every outcome is persisted
        stop?.let { throw it }
    }

    // endregion

    /** The problem with an entry or its record that makes it a record-level error (no request is sent), null if none */
    private fun entryProblem(
        target: QueueSyncUpTarget,
        entry: JSONObject,
        kind: SyncQueue.Kind?,
        soupName: String,
        recordId: String,
        sobjectType: String,
        recordEntryId: Long
    ): String? = when {
        kind == null -> "Unknown kind of queue entry: ${entry.opt(SyncQueue.KIND)}"
        sobjectType.isEmpty() -> "Queue entry has no ${SyncQueue.SOBJECT_TYPE}"
        kind == SyncQueue.Kind.CREATE && target.entryUnsupportedExternalIdType(entry) != null ->
            target.entryUnsupportedExternalIdType(entry)
        kind == SyncQueue.Kind.UPDATE && target.entryImpreciseUpdateProblem(entry) != null ->
            target.entryImpreciseUpdateProblem(entry)
        kind == SyncQueue.Kind.CREATE && isAmbiguousReference(soupName, recordId) ->
            "Local id $recordId is used in several soups and other entries point to it: which record they mean cannot be told"
        !store.hasSoup(soupName) -> "Soup $soupName does not exist"
        recordEntryId == -1L -> "Record $recordId does not exist in $soupName"
        else -> null
    }

    /** Persists the outcome of a request of an entry (a single response or a sub-response of a batch): the same code for both */
    @Throws(Exception::class)
    private fun applyResult(
        target: QueueSyncUpTarget,
        entryId: Long,
        entry: JSONObject,
        kind: SyncQueue.Kind,
        soupName: String,
        recordId: String,
        sobjectType: String,
        recordEntryId: Long,
        result: QueueSyncUpTarget.ReplayResult,
        release: () -> Unit
    ) {
        when (result.outcome) {
            Outcome.SUCCESS -> {
                // Only a write the server accepted (2xx) can move an external id
                if (result.serverChanged) serverWriteSucceeded()
                onSuccess(target, entryId, entry, kind, soupName, recordId, recordEntryId, result.serverId)
            }
            Outcome.RECORD_ERROR ->
                if (kind == SyncQueue.Kind.UPDATE && result.isRecordGone) {
                    recordGone(target, entryId, entry, soupName, recordId, sobjectType, recordEntryId, result.error ?: "Unknown error")
                } else {
                    permanentError(target, entryId, entry, soupName, recordId, recordEntryId, result.error ?: "Unknown error", afterPersist = release)
                }
            Outcome.TRANSPORT_ERROR -> {
                if (result.accepted) entry.put(SyncQueue.ACCEPTED_UNRESOLVED, true) // persisted by recordFailure
                recordFailure(target, entryId, entry, result.error ?: "Unknown error")
                throw MobileSyncException("Sync up of $kind $sobjectType $recordId failed: ${result.error}")
            }
        }
    }

    /** What the conflict check decided for an entry */
    private enum class CheckDecision {
        /** Send the entry (no check, or it passed) */
        SEND,

        /** The check passed and the server record of a DELETE is already gone: nothing to send */
        ALREADY_DELETED,

        /** The check parked the entry (conflict, record-level error): nothing more to do with it */
        HANDLED
    }

    /**
     * Per-record conflict check, for an UPDATE or DELETE of a server record under `LEAVE_IF_CHANGED` (see
     * [QueueSyncUpTarget.checkConflict]). Done once per record per run, at the first entry of the record that is
     * reached, unless the entry was retried (`skipConflictCheck`, which also decides the record for the run) or
     * the record was created by this run. A conflict parks the entry with its dependants even under `STOP`: it is
     * a decision, not a failure. A record-level error of the retrieve is a permanent error of the entry; a
     * transient one fails the sync with the entry still pending.
     */
    @Throws(Exception::class)
    private fun conflictCheck(
        target: QueueSyncUpTarget,
        entryId: Long,
        entry: JSONObject,
        kind: SyncQueue.Kind,
        soupName: String,
        recordId: String,
        sobjectType: String,
        recordEntryId: Long
    ): CheckDecision {
        val localDate = conflictLookupDate(target, entry, kind, soupName, recordId, sobjectType, recordEntryId)
            ?: return CheckDecision.SEND
        val key = sobjectType to orderKey(recordId)
        val isDelete = kind == SyncQueue.Kind.DELETE
        // The entry may be removed (a sync down in OVERWRITE) or parked while the request is in flight: it is
        // revalidated before any outcome is handled, and the record is only marked checked for a surviving entry
        fun alive() = SyncQueue.readEntry(store, entryId)?.optString(SyncQueue.STATUS) == SyncQueue.Status.PENDING.name
        val check = try {
            target.checkConflict(syncManager, sobjectType, recordId, localDate, isDelete)
        } catch (e: Exception) {
            if (!alive()) return CheckDecision.HANDLED
            recordFailure(target, entryId, entry, e.message ?: e.toString())
            throw e
        }
        // The sync may have been stopped while the request was in flight: do not go on to the write it precedes
        checkIfStopRequested()
        if (!alive()) return CheckDecision.HANDLED
        checkedRecords.add(key)
        return conflictVerdict(target, entryId, entry, kind, soupName, recordId, sobjectType, recordEntryId, check)
    }

    /**
     * The decisions of the conflict check that need no request. Returns null when the entry is to be sent without a
     * lookup (and, when the record is decided for the run, marks it so), or the local modification date to compare the
     * server one with.
     */
    private fun conflictLookupDate(
        target: QueueSyncUpTarget,
        entry: JSONObject,
        kind: SyncQueue.Kind,
        soupName: String,
        recordId: String,
        sobjectType: String,
        recordEntryId: Long
    ): String? {
        if (kind == SyncQueue.Kind.CREATE || SyncTarget.isLocalId(recordId) || sync.mergeMode != MergeMode.LEAVE_IF_CHANGED) {
            return null
        }
        val key = sobjectType to orderKey(recordId)
        // Decided once for the record, whatever the outcome: the entries after it are never compared with its own send
        if (key in checkedRecords) return null
        if (entry.optBoolean(SyncQueue.SKIP_CONFLICT_CHECK)) {
            checkedRecords.add(key)
            return null
        }
        val record = store.retrieve(soupName, recordEntryId).optJSONObject(0)
        val localDate = record?.let { JSONObjectHelper.optString(it, target.modificationDateFieldName) }
        // No local date: nothing to compare with, the entry is sent (a DELETE relies on the 404 handling)
        if (localDate.isNullOrEmpty()) {
            checkedRecords.add(key)
            return null
        }
        return localDate
    }

    /** What the conflict check decides for an entry from the answer of its lookup */
    @Throws(Exception::class)
    private fun conflictVerdict(
        target: QueueSyncUpTarget,
        entryId: Long,
        entry: JSONObject,
        kind: SyncQueue.Kind,
        soupName: String,
        recordId: String,
        sobjectType: String,
        recordEntryId: Long,
        check: QueueSyncUpTarget.ConflictResult,
        expected: JSONObject? = null
    ): CheckDecision {
        val isDelete = kind == SyncQueue.Kind.DELETE
        return when (check.outcome) {
            Outcome.SUCCESS -> when {
                check.conflict -> {
                    permanentError(
                        target, entryId, entry, soupName, recordId, recordEntryId,
                        if (check.remoteDeleted) DELETED_ERROR else CONFLICT_ERROR, forcePark = true, expected = expected
                    )
                    CheckDecision.HANDLED
                }
                isDelete && check.remoteDeleted -> CheckDecision.ALREADY_DELETED
                else -> CheckDecision.SEND
            }
            Outcome.RECORD_ERROR -> {
                permanentError(target, entryId, entry, soupName, recordId, recordEntryId, check.error ?: "Unknown error", expected = expected)
                CheckDecision.HANDLED
            }
            Outcome.TRANSPORT_ERROR -> {
                recordFailure(target, entryId, entry, check.error ?: "Unknown error")
                throw MobileSyncException("Conflict check of $kind $sobjectType $recordId failed: ${check.error}")
            }
        }
    }

    /**
     * A write the server accepted may have moved an external id: the cached destinations are dropped and
     * the deferred upserts are looked up again before an entry that could target them is considered
     * (see [refreshDeferredDestinations]).
     */
    private fun serverWriteSucceeded() {
        destinations.clear()
        for ((id, _) in deferredUpserts) staleUpserts.add(id)
    }

    /**
     * The server says the record of an UPDATE does not exist anymore. `OVERWRITE`: the record is created
     * again from the record soup (a plain POST of the fields of `fieldlist` present in the record) and
     * the answer is handled like a CREATE whose local id is the old id. `LEAVE_IF_CHANGED`: permanent
     * error, the app can see that the record was deleted remotely. Also a permanent error when there is no
     * `fieldlist` (the createable fields cannot be guessed) or when the re-create is rejected.
     */
    @Throws(Exception::class)
    private fun recordGone(
        target: QueueSyncUpTarget,
        entryId: Long,
        entry: JSONObject,
        soupName: String,
        recordId: String,
        sobjectType: String,
        recordEntryId: Long,
        error: String
    ) {
        // A sync down may have saved the record, and dropped the entry, while the update was in flight: nothing to recover
        if (isGone(entryId)) return
        if (sync.mergeMode == MergeMode.LEAVE_IF_CHANGED) {
            permanentError(target, entryId, entry, soupName, recordId, recordEntryId, error, forcePark = true)
            return
        }
        val fieldlist = sync.options.fieldlist
        if (fieldlist.isNullOrEmpty()) {
            permanentError(target, entryId, entry, soupName, recordId, recordEntryId, NO_FIELDLIST_ERROR, forcePark = true)
            return
        }
        // The app may have removed the soup, or the row, while the update was in flight
        // (one transaction: the soup cannot be removed between the check and the read)
        val record = SyncQueue.inTransaction(store, soupName) { rowOfRecord(target, soupName, recordEntryId, recordId) }
        if (record == null) {
            permanentError(target, entryId, entry, soupName, recordId, recordEntryId, "Record $recordId does not exist in $soupName")
            return
        }
        // Re-create only when it is clearly safe, otherwise park the update: the replayed UPDATE must be the only queue entry of
        // the record, the target must have no external id for it (an upsert key could match another record), and the body must
        // hold no reference to a record that is queued, blocked, or not yet created. The checks and the body come from the same
        // reads, in one transaction: a sync down may have rewritten a reference or dropped the entry since this replay read them
        val extField = target.externalIdFieldName
        var rowGone = false
        val built = SyncQueue.inTransaction(store, soupName) {
            val freshEntry = SyncQueue.readEntry(store, entryId) ?: return@inTransaction null
            val freshRecord = rowOfRecord(target, soupName, recordEntryId, recordId)
            if (freshRecord == null) {
                rowGone = true
                return@inTransaction null
            }
            val onlyEntry = SyncQueue.findEntriesReferencing(store, recordId).none {
                it.optString(SyncQueue.SOUP_NAME) == soupName && it.optString(SyncQueue.RECORD_ID) == recordId &&
                    it.getLong(SmartStore.SOUP_ENTRY_ID) != entryId
            }
            val hasKey = extField != null && SmartStore.project(freshRecord, extField)
                ?.let { it != JSONObject.NULL && it.toString().isNotEmpty() } == true
            // Compared by their 15 characters (a false match only parks)
            val unsafeIds = SyncQueue.queuedRecordIds(store).map { orderKey(it) }.toSet() + blocks.ids
            val body = HashMap<String, Any>()
            var unsafeReference = false
            val entryChanges = freshEntry.optJSONObject(SyncQueue.CHANGES)
            for (field in fieldlist) {
                // Never sent: the id, the modification date (read-only), the attributes, the sync bookkeeping fields and the SmartStore fields
                if (field == target.idFieldName || field == target.modificationDateFieldName || field == Constants.ID || field == Constants.ATTRIBUTES ||
                    field.startsWith("__") || field.startsWith("_soup") || !freshRecord.has(field)
                ) continue
                // The value of the replayed entry wins over the row's, mapped to the ids of the records created earlier in this run
                val value = if (entryChanges?.has(field) == true) entryChanges.get(field) else freshRecord.get(field)
                val mapped = if (value is String) mapRef(value) else value
                if (mapped is String && (SyncTarget.isLocalId(mapped) || orderKey(mapped) in unsafeIds ||
                        (looksLikeServerId(mapped) && (staleUpserts.isNotEmpty() || blocks.types.isNotEmpty())))
                ) unsafeReference = true
                // A cleared field (JSON null) is sent as null, like any CREATE or PATCH does: the server must not apply its default
                body[field] = mapped
            }
            body to (!onlyEntry || hasKey || unsafeReference)
        }
        if (rowGone) {
            // The record was evicted meanwhile: its entries cannot be replayed, report it like the same case before the lookup
            permanentError(target, entryId, entry, soupName, recordId, recordEntryId, "Record $recordId does not exist in $soupName")
            return
        }
        // The entry was dropped by a sync down meanwhile: nothing to recover
        if (built == null) return
        val (body, mustPark) = built
        if (mustPark) {
            permanentError(target, entryId, entry, soupName, recordId, recordEntryId, NOT_RECREATED_ERROR, forcePark = true)
            return
        }
        // The sync may have been stopped while the update was in flight: do not go on to the POST
        checkIfStopRequested()
        val result = try {
            target.recreate(syncManager, sobjectType, body)
        } catch (e: Exception) {
            recordFailure(target, entryId, entry, e.message ?: e.toString())
            throw e
        }
        when (result.outcome) {
            Outcome.SUCCESS -> {
                // A re-create under OVERWRITE may give an external id to another record, like any accepted write
                serverWriteSucceeded()
                // A sync down may have saved the record and dropped the entry while the POST was in flight: the row
                // (and the edits queued since) belong to the old id and are left as they are. The record just created
                // stays on the server, orphaned: a POST cannot be undone
                // (onSuccess checks it inside its transaction, nothing is changed locally if the entry is gone)
                // The answer is handled like the one of a CREATE for the old id: the UPDATE entry goes, the record
                // gets the new id, the entries that name the old id are rewritten
                onSuccess(target, entryId, entry, SyncQueue.Kind.CREATE, soupName, recordId, recordEntryId, result.serverId)
            }
            Outcome.RECORD_ERROR -> permanentError(target, entryId, entry, soupName, recordId, recordEntryId, result.error ?: "Unknown error")
            Outcome.TRANSPORT_ERROR -> {
                recordFailure(target, entryId, entry, result.error ?: "Unknown error")
                throw MobileSyncException("Re-create of $sobjectType $recordId failed: ${result.error}")
            }
        }
    }

    /** Returns the soup entry id of the record, or -1 if the soup, the index or the record is missing */
    @Throws(JSONException::class)
    private fun findRecordEntryId(target: QueueSyncUpTarget, soupName: String, recordId: String): Long =
        if (store.hasSoup(soupName) && store.hasIndexForPath(soupName, target.idFieldName)) {
            store.lookupSoupEntryId(soupName, target.idFieldName, recordId)
        } else {
            -1L
        }

    /**
     * The row at [recordEntryId] if it is still the row of [recordId] (null when the soup or the row is gone, or when a soup
     * the app dropped and created again put another record at that soup entry id). Call it inside a transaction.
     */
    @Throws(JSONException::class)
    private fun rowOfRecord(target: QueueSyncUpTarget, soupName: String, recordEntryId: Long, recordId: String): JSONObject? {
        if (recordEntryId == -1L || !store.hasSoup(soupName)) return null
        val row = store.retrieve(soupName, recordEntryId).optJSONObject(0) ?: return null
        return row.takeIf { it.optString(target.idFieldName) == recordId }
    }

    @Throws(JSONException::class)
    private fun onSuccess(
        target: QueueSyncUpTarget,
        entryId: Long,
        entry: JSONObject,
        kind: SyncQueue.Kind,
        soupName: String,
        recordId: String,
        recordEntryId: Long,
        serverId: String?,
        expected: JSONObject? = null
    ) {
        SyncQueue.inTransaction(store, soupName) {
            // A sync down may have dropped the entry while it was in flight (and the app queued new edits since)
            val stillQueued = SyncQueue.readEntry(store, entryId) != null
            if (!stillQueued) {
                // Dropped by a sync down (the server version won) while the request was in flight, the row and the edits
                // queued since are the ones the sync down left: nothing is changed locally. What the request created on
                // the server stays there, not linked to any local row: a request cannot be undone
                MobileSyncLogger.w(TAG, "Queue entry $entryId was dropped while its request was in flight: not applied to $soupName $recordId")
                return@inTransaction
            }
            if (expected != null && !sameEntry(SyncQueue.readEntry(store, entryId)!!, expected)) {
                staleOutcome = true // rewritten since the check: the result is not this entry's
                return@inTransaction
            }
            store.delete(SyncQueue.QUEUE_SOUP, entryId)
            // The soup may have been removed by the app while the request was in flight: nothing to update locally
            // and the row must still be the record's: the app may have replaced the soup, and a new row can take the soup entry id
            val record = rowOfRecord(target, soupName, recordEntryId, recordId)
            when (kind) {
                SyncQueue.Kind.CREATE -> {
                    if (serverId.isNullOrBlank()) throw MobileSyncException("No id returned for $recordId")
                    idMap[soupName to orderKey(recordId)] = serverId
                    refMap[orderKey(recordId)] = serverId
                    // The server record was just written: its later entries in this run are not compared with it
                    checkedRecords.add(entry.optString(SyncQueue.SOBJECT_TYPE) to orderKey(serverId))
                    // Rewrite the entries first: the check below must see them under the server id
                    val referencingRows = rewritePendingEntries(target, soupName, recordId, serverId)
                    // Only a local id is replaced in the rows (the entry rewrite above also runs for the 404 re-create, where
                    // recordId is an old server id: top-level fields equal to it are legitimate values of other records)
                    val remapRows = SyncTarget.isLocalId(recordId)
                    if (remapRows) remapLookupRows(target, recordId, serverId, referencingRows)
                    if (record != null) {
                        // A self-reference of the record is remapped before the merge below (fields copied from an existing row are not)
                        if (remapRows) replaceLocalIdInRow(target, record, recordId, serverId)
                        var baseline: Any? = null // the last sync-down date of the record, if the soup already holds it
                        // The server record may already be in the soup (sync down, upsert that hit an existing record)
                        // The row may hold the same record under its other (15 / 18 chars) form of the id
                        val existing = equivalentIds(serverId)
                            .map { store.lookupSoupEntryId(soupName, target.idFieldName, it) }
                            .firstOrNull { it != -1L && it != recordEntryId } ?: -1L
                        if (existing != -1L) {
                            val existingId = store.retrieve(soupName, existing).optJSONObject(0)?.optString(target.idFieldName) ?: serverId
                            // Fields the upsert did not carry stay as the existing row has them; the CREATE row's own win
                            store.retrieve(soupName, existing).optJSONObject(0)?.let { other ->
                                baseline = other.opt(target.modificationDateFieldName)
                                for (key in other.keys()) {
                                    if (!record.has(key) && key != SmartStore.SOUP_ENTRY_ID && key != SmartStore.SOUP_LAST_MODIFIED_DATE) {
                                        record.put(key, other.get(key))
                                    }
                                }
                            }
                            store.delete(soupName, existing)
                            // The deleted row held the later local edits of that record: they are
                            // queued after this CREATE, so they go over the surviving row, in order
                            applyLaterEntries(record, soupName, listOf(serverId, existingId), entry.getLong(SyncQueue.SEQUENCE))
                            // The edits queued under the other form of the id now belong to the surviving row
                            // (only their recordId: the alias is a server id, not a temp id)
                            if (existingId != serverId) SyncQueue.renameRecordId(store, soupName, existingId, serverId)
                        }
                        // The date in the created row came from the app: the conflict check must never use it. It is the
                        // last sync-down date of the existing row if there is one, otherwise none (later checks skip)
                        val dateField = target.modificationDateFieldName
                        if (baseline != null && baseline != JSONObject.NULL) record.put(dateField, baseline) else record.remove(dateField)
                        record.put(target.idFieldName, serverId)
                        record.remove(SyncTarget.LAST_ERROR) // the CREATE went through
                        updateFlags(target, record, SyncQueue.otherEntryKinds(store, soupName, serverId, entryId), created = true)
                        updateOrThrow(soupName, record, recordEntryId)
                    } else {
                        MobileSyncLogger.w(TAG, "Record $recordId is gone from $soupName, only queue entries are updated")
                    }
                }

                SyncQueue.Kind.UPDATE -> {
                    if (record != null) {
                        updateFlags(target, record, SyncQueue.otherEntryKinds(store, soupName, recordId, entryId), created = false)
                        updateOrThrow(soupName, record, recordEntryId)
                    }
                }

                SyncQueue.Kind.DELETE -> {
                    // The record is gone: its other entries (a rejected CREATE or UPDATE, for instance)
                    // have nothing left to apply to
                    SyncQueue.deleteEntriesForRecord(store, soupName, recordId)
                    if (record != null) store.delete(soupName, recordEntryId)
                }
            }
        }
    }

    /** Applies the `changes` of the entries queued after [sequence] for the record, in sequence order, and its pending DELETE */
    @Throws(JSONException::class)
    private fun applyLaterEntries(record: JSONObject, soupName: String, recordIds: List<String>, sequence: Long) {
        // The edits of both rows (temp row and duplicate) are replayed in the order they were queued
        val entries = recordIds.distinct().flatMap { SyncQueue.entriesAfter(store, soupName, it, sequence) }
            .sortedBy { it.getLong(SyncQueue.SEQUENCE) }
        for (later in entries) {
            when (later.optString(SyncQueue.KIND)) {
                SyncQueue.Kind.UPDATE.name -> later.optJSONObject(SyncQueue.CHANGES)?.let { changes ->
                    for (key in changes.keys()) record.put(key, changes.get(key))
                }
                SyncQueue.Kind.DELETE.name -> record.put(SyncTarget.LOCALLY_DELETED, true)
            }
        }
    }

    /**
     * Sets the dirty flags of a record after one of its entries was replayed: clean when no later
     * entry is pending, otherwise still dirty for them (`__locally_deleted__` is left as it is, so a
     * pending DELETE stays flagged). `__last_error__` is removed only when the record is cleaned.
     */
    @Throws(JSONException::class)
    private fun updateFlags(target: QueueSyncUpTarget, record: JSONObject, others: Set<SyncQueue.Kind>, created: Boolean) {
        if (others.isEmpty()) {
            target.cleanRecord(record)
            return
        }
        // Still dirty: the other entries (earlier failed ones included) are unsent edits, so the
        // error of the record is kept
        if (created) record.put(SyncTarget.LOCALLY_CREATED, false)
        record.put(SyncTarget.LOCAL, true)
        record.put(SyncTarget.LOCALLY_UPDATED, SyncQueue.Kind.UPDATE in others)
    }

    /** Replaces [localId] (a local id, or the old id of a re-created record) by [serverId] in the entries (any status) that reference it: as `recordId` for the
     * entries of [soupName] (the soup of the created record), as `parentRef` or `changes` value for any entry.
     *
     * @return the `(soupName, recordId)` of the entries, other than those of the created record itself, whose top-level `changes`
     * values hold [localId] exactly (read before the rewrite): the rows of these records may hold it too ([remapLookupRows]) */
    @Throws(JSONException::class)
    private fun rewritePendingEntries(target: QueueSyncUpTarget, soupName: String, localId: String, serverId: String): Set<Pair<String, String>> {
        val referencingRows = LinkedHashSet<Pair<String, String>>()
        for (pending in SyncQueue.findEntriesReferencing(store, localId)) {
            // The entry query only pre-filters: the decoded values decide
            val entrySoup = pending.optString(SyncQueue.SOUP_NAME)
            val entryRecordId = pending.optString(SyncQueue.RECORD_ID)
            if (!(entrySoup == soupName && entryRecordId == localId) &&
                entrySoup.isNotEmpty() && entryRecordId.isNotEmpty() &&
                pending.optJSONObject(SyncQueue.CHANGES)?.let { holdsExactly(it, localId) } == true
            ) {
                referencingRows.add(entrySoup to entryRecordId)
            }
            // A local id in the external id field means a plain create: remapping must not turn it into an upsert
            val extField = target.externalIdFieldName
            // (the old server id of a re-created record is a valid external id: that create stays an upsert)
            if (SyncTarget.isLocalId(localId) && extField != null && pending.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name &&
                pending.optJSONObject(SyncQueue.CHANGES)?.opt(extField) == localId
            ) {
                pending.put(SyncQueue.PLAIN_CREATE, true)
                updateOrThrow(SyncQueue.QUEUE_SOUP, pending, pending.getLong(SmartStore.SOUP_ENTRY_ID))
            }
            // The external id of a CREATE that holds the old server id of a re-created record stays on that value
            val keepField = extField?.takeIf { !SyncTarget.isLocalId(localId) && pending.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name }
            if (SyncQueue.replaceId(pending, soupName, localId, serverId, keepField)) {
                updateOrThrow(SyncQueue.QUEUE_SOUP, pending, pending.getLong(SmartStore.SOUP_ENTRY_ID))
            }
        }
        return referencingRows
    }

    /** True if a top-level value of [json] is the string [value] */
    private fun holdsExactly(json: JSONObject, value: String): Boolean =
        json.keys().asSequence().any { json.opt(it) == value }

    /**
     * Rewrites, in the record rows named by [rows], the top-level string fields that are exactly [localId] to [serverId], in place
     * and inside the transaction of the replay. Soups that do not exist or do not index the id field, and rows that are gone, are
     * skipped; a failed write throws (the transaction is rolled back and the CREATE is replayed again).
     */
    @Throws(JSONException::class)
    private fun remapLookupRows(target: QueueSyncUpTarget, localId: String, serverId: String, rows: Set<Pair<String, String>>) {
        for ((rowSoup, rowRecordId) in rows) {
            val rowEntryId = findRecordEntryId(target, rowSoup, rowRecordId)
            val row = rowOfRecord(target, rowSoup, rowEntryId, rowRecordId) ?: continue
            if (replaceLocalIdInRow(target, row, localId, serverId)) {
                beforeRowRemapWrite?.invoke(rowSoup, rowRecordId)
                updateOrThrow(rowSoup, row, rowEntryId)
            }
        }
    }

    /**
     * Sets to [serverId] the top-level string fields of [row] that are exactly [localId]. The id field, the internal
     * fields (`__...__`) and the modification date are never touched.
     * @return true if a field changed
     */
    @Throws(JSONException::class)
    private fun replaceLocalIdInRow(target: QueueSyncUpTarget, row: JSONObject, localId: String, serverId: String): Boolean {
        var modified = false
        for (key in row.keys().asSequence().toList()) {
            if (key == target.idFieldName || key == target.modificationDateFieldName || key.startsWith("__")) continue
            if (row.opt(key) == localId) {
                row.put(key, serverId)
                modified = true
            }
        }
        return modified
    }

    /** SmartStore answers null when it did not write: throwing rolls the whole transaction back */
    @Throws(JSONException::class)
    /**
     * A sync down may drop an entry while its request is in flight (the server version won). Whatever the answer
     * is, nothing is left to record or recover for a dropped entry: callers re-read it and do nothing when it is gone.
     */
    private fun isGone(entryId: Long): Boolean = SyncQueue.readEntry(store, entryId) == null

    private fun updateOrThrow(soupName: String, element: JSONObject, soupEntryId: Long, handleTx: Boolean = false) {
        store.update(soupName, element, soupEntryId, handleTx)
            ?: throw MobileSyncException("Failed to update entry $soupEntryId of $soupName")
    }

    /**
     * A permanent (record-level) error of an entry. `PARK`: the entry is parked with its dependants and the
     * sync goes on. `STOP`: the error is written in the entry, which stays pending, and the sync fails.
     * Either way, [QueueSyncUpTarget.maxAttempts] parks the entry once reached.
     */
    @Throws(Exception::class)
    private fun permanentError(
        target: QueueSyncUpTarget,
        entryId: Long,
        entry: JSONObject,
        soupName: String,
        recordId: String,
        recordEntryId: Long,
        error: String,
        sent: Boolean = true,
        forcePark: Boolean = false,
        afterPersist: () -> Unit = {},
        expected: JSONObject? = null
    ) {
        MobileSyncLogger.w(TAG, "Queue entry $entryId failed: $error")
        if (isGone(entryId)) return
        // forcePark: the record is gone on the server, the app must see it (parked) whatever the policy
        if (target.onPermanentError == PermanentErrorPolicy.STOP && !forcePark) {
            // Dropped by a sync down meanwhile: nothing was recorded, nothing to stop for
            if (!recordFailure(target, entryId, entry, error)) return
            throw MobileSyncException("Sync up of queue entry $entryId stopped: $error")
        }
        // The run goes on: the dependants that need no request are parked in the same transaction; the upsert
        // CREATEs whose destination must be looked up are decided when the replay reaches them
        parkEntry(target, entryId, entry, soupName, recordId, recordEntryId, error, expected = expected)
        // Only a guarded save (lookup outcome) can be stale: the flag is never read for the other callers
        if (expected != null && staleOutcome) return
        afterPersist()
        // An upsert parked before its request (its local row is gone, for instance) may still land on the record that owns its
        // key once repaired: its destination is looked up too, so that later edits of that record wait behind it
        val lookupPossible = entry.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name &&
            entry.optString(SyncQueue.SOBJECT_TYPE).isNotEmpty() && target.entryUpsertExternalId(entry) != null
        if ((sent || lookupPossible) && remaining > 0 && needsDestination(entry)) {
            // Tracked like a deferred upsert: a later write may move its external id to another record
            if (entry.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name && target.entryUpsertExternalId(entry) != null) {
                deferredUpserts.add(entryId to entry)
                rejectedUpserts.add(entryId)
            }
            blockDestination(target, entryId, entry, counted = true)
        }
    }

    /**
     * Parks the entry with its error (`lastError`, `attempts` + 1, `__last_error__` of the record) in one
     * transaction, and, when [parkDependants] (the run ends here), its dependants too (status only, the rules
     * that need no request; the others are parked by the next run, which checks every entry against the
     * parked ones). The record stays dirty, so a sync down in `LEAVE_IF_CHANGED` does not overwrite it.
     */
    @Throws(JSONException::class)
    private fun parkEntry(
        target: QueueSyncUpTarget,
        entryId: Long,
        entry: JSONObject,
        soupName: String,
        recordId: String,
        recordEntryId: Long,
        error: String,
        parkDependants: Boolean = true,
        expected: JSONObject? = null
    ): Boolean {
        return SyncQueue.inTransaction(store, soupName) {
            // Checked under the lock of the save paths of a sync down: one that commits later cannot drop the entry under the write
            if (isGone(entryId)) return@inTransaction false
            if (expected != null) {
                val now = SyncQueue.readEntry(store, entryId) ?: return@inTransaction false
                if (!sameEntry(now, expected)) {
                    staleOutcome = true // rewritten since the check: nothing is written
                    return@inTransaction false
                }
            }
            block(target, soupName, recordId, entry)
            rowOfRecord(target, soupName, recordEntryId, recordId)?.let { record ->
                record.put(SyncTarget.LAST_ERROR, error)
                updateOrThrow(soupName, record, recordEntryId)
            }
            // Only the failure fields go on the row as it is now: a sync down may have remapped its references meanwhile
            val fresh = SyncQueue.readEntry(store, entryId) ?: return@inTransaction false
            val parkedAttempts = entry.optInt(SyncQueue.ATTEMPTS) + 1
            for (e in listOf(entry, fresh)) {
                e.put(SyncQueue.LAST_ERROR, error)
                e.put(SyncQueue.ATTEMPTS, parkedAttempts)
                if (entry.optBoolean(SyncQueue.ACCEPTED_UNRESOLVED)) e.put(SyncQueue.ACCEPTED_UNRESOLVED, true)
                e.put(SyncQueue.STATUS, SyncQueue.Status.PARKED.name)
            }
            updateOrThrow(SyncQueue.QUEUE_SOUP, fresh, entryId)
            if (parkDependants) parkDependants(target, entry)
            true
        }
    }

    /**
     * After a write that succeeded, the record a deferred upsert would land on may have changed (an
     * external id was given to another record). Before an entry that addresses a server record (or is
     * an upsert itself) of the same object type is considered, the destination is looked up again, so
     * that the edit waits when it now targets the destination of the deferred upsert.
     */
    @Throws(Exception::class)
    private fun refreshDeferredDestinations(target: QueueSyncUpTarget, entry: JSONObject) {
        val soupName = entry.optString(SyncQueue.SOUP_NAME)
        val recordId = mapId(soupName, entry.optString(SyncQueue.RECORD_ID))
        val addressesServerRecord = !SyncTarget.isLocalId(recordId) ||
            (entry.optString(SyncQueue.KIND) == SyncQueue.Kind.CREATE.name && target.entryUpsertExternalId(entry) != null)
        // An entry of any type may refer to the record the upsert now resolves to (parentRef or a value in changes)
        val refersToServerRecord = refersToServerId(entry)
        if (!addressesServerRecord && !refersToServerRecord) return
        val sobjectType = entry.optString(SyncQueue.SOBJECT_TYPE)
        // A snapshot: a lookup below may find that the app discarded a source, which removes it from the list
        for ((entryId, snapshot) in deferredUpserts.toList()) {
            if (entryId in staleUpserts && (refersToServerRecord || snapshot.optString(SyncQueue.SOBJECT_TYPE) == sobjectType)) {
                staleUpserts.remove(entryId)
                // The snapshot taken when the upsert was deferred may predate a remap of its references: use the current row
                val current = SyncQueue.readEntry(store, entryId) ?: continue
                // Decided on the queue as it is now: a delete queued since needs no lookup
                if (!needsDestination(current)) continue
                blockDestination(target, entryId, current, counted = entryId in rejectedUpserts)
            }
        }
    }

    private fun looksLikeServerId(value: String?) =
        value != null && (value.length == 15 || value.length == 18) && !SyncTarget.isLocalId(value) &&
            value.all { it.code < 128 && it.isLetterOrDigit() }

    /** Whether the parentRef or a string value of the changes of [entry] looks like a server id (15 or 18 alphanumerics, not a local id). */
    private fun refersToServerId(entry: JSONObject): Boolean {
        fun isServerId(value: String?) = looksLikeServerId(value)
        if (isServerId(entry.optString(SyncQueue.PARENT_REF, null))) return true
        val changes = entry.optJSONObject(SyncQueue.CHANGES) ?: return false
        return changes.keys().asSequence().any { isServerId(changes.opt(it) as? String) }
    }

    /**
     * True when a temp id older versions let two soups share is the target of references: the
     * `parentRef` or `changes` of a pending entry cannot be attributed to one of the records
     */
    @Throws(JSONException::class)
    private fun isAmbiguousReference(soupName: String, recordId: String): Boolean {
        if (!SyncTarget.isLocalId(recordId)) return false
        if (SyncQueue.soupsUsingId(store, null, recordId).size < 2) return false
        return SyncQueue.findEntriesReferencing(store, recordId).any { other ->
            other.opt(SyncQueue.PARENT_REF) == recordId ||
                other.optJSONObject(SyncQueue.CHANGES)?.let { c -> c.keys().asSequence().any { c.opt(it) == recordId } } == true
        }
    }

    /**
     * The id used to compare records for ordering: the 15- and 18-character forms of a server id
     * are the same record (the 18 characters are the 15 plus a case checksum). Local ids and rows
     * lookups are not affected.
     */
    private fun equivalentIds(id: String): List<String> = when {
        SyncTarget.isLocalId(id) -> listOf(id)
        id.length == 18 -> listOf(id, id.substring(0, 15))
        id.length == 15 && id.all { it.code < 128 && it.isLetterOrDigit() } -> listOf(id, id + checksumSuffix(id))
        else -> listOf(id)
    }

    /** The 3 characters that extend a 15-char Salesforce id to its 18-char form */
    private fun checksumSuffix(id15: String): String =
        (0 until 3).map { chunk ->
            val bits = (0 until 5).sumOf { i -> if (id15[chunk * 5 + i] in 'A'..'Z') 1 shl i else 0 }
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ012345"[bits]
        }.joinToString("")

    private fun orderKey(id: String): String =
        if (id.length == 18 && !SyncTarget.isLocalId(id)) id.substring(0, 15) else id

    /**
     * An upsert CREATE that was rejected or deferred may be meant for an existing record: later entries
     * that address that record (any soup) must not go before it. The destination is resolved by the id
     * lookup: found, its id is blocked; not found, nothing more to block; inconclusive, every later entry
     * of the type for a server id waits; a failed lookup fails the sync (one attempt counted on the entry).
     */
    @Throws(Exception::class)
    private fun blockDestination(target: QueueSyncUpTarget, entryId: Long, entry: JSONObject, counted: Boolean) {
        if (entry.optString(SyncQueue.KIND) != SyncQueue.Kind.CREATE.name) return
        val externalId = target.entryUpsertExternalId(entry) ?: return
        val sobjectType = entry.optString(SyncQueue.SOBJECT_TYPE)
        val destination = resolveDestination(target, entryId, entry, sobjectType, externalId, counted)
        when (destination.kind) {
            QueueSyncUpTarget.DestinationKind.FOUND -> mark(entryId) {
                typedIds.add(sobjectType to orderKey(destination.id!!))
                ids.add(orderKey(destination.id))
            }
            QueueSyncUpTarget.DestinationKind.NOT_FOUND -> {}
            else -> mark(entryId) { types.add(sobjectType) }
        }
    }

    /**
     * Looks up the record an upsert would land on, once per (object type, value) in a run. A failed
     * lookup fails the sync and counts one attempt on the entry, unless [counted] (the entry was just rejected).
     */
    @Throws(Exception::class)
    private fun resolveDestination(
        target: QueueSyncUpTarget,
        entryId: Long,
        entry: JSONObject,
        sobjectType: String,
        externalId: String,
        counted: Boolean = false
    ): QueueSyncUpTarget.Destination {
        // The app may discard the entry at any time: whatever it was for, nothing is learned from a lookup for it
        fun gone() = (SyncQueue.readEntry(store, entryId) == null).also { if (it) dropSource(entryId) }
        if (gone()) return DESTINATION_OF_DISCARDED
        destinations[sobjectType to externalId]?.let { return it }
        val destination = try {
            target.lookupDestination(syncManager, sobjectType, externalId)
        } catch (e: Exception) {
            if (gone()) return DESTINATION_OF_DISCARDED
            if (!counted) recordFailure(target, entryId, entry, e.message ?: e.toString())
            throw e
        }
        if (gone()) return DESTINATION_OF_DISCARDED // whatever the outcome: success, inconclusive or error
        if (destination.kind == QueueSyncUpTarget.DestinationKind.TRANSPORT_ERROR) {
            if (!counted) recordFailure(target, entryId, entry, destination.error ?: "Unknown error")
            throw MobileSyncException("Lookup of the destination of $sobjectType $externalId failed: ${destination.error}")
        }
        destinations[sobjectType to externalId] = destination
        // The sync may have been stopped while the lookup was in flight: do not go on to the write it precedes
        checkIfStopRequested()
        return destination
    }

    /**
     * Counts a failed attempt on the entry and keeps the error. The entry stays pending (the caller then
     * fails the sync), unless [QueueSyncUpTarget.maxAttempts] is reached: then it is parked with its dependants.
     */
    @Throws(JSONException::class)
    private fun recordFailure(target: QueueSyncUpTarget, entryId: Long, entry: JSONObject, error: String): Boolean {
        if (isGone(entryId)) return false // discarded meanwhile (by the app or a sync down): nothing to count on it
        val attempts = entry.optInt(SyncQueue.ATTEMPTS) + 1
        if (target.maxAttempts > 0 && attempts >= target.maxAttempts) {
            val soupName = entry.optString(SyncQueue.SOUP_NAME)
            val recordId = mapId(soupName, entry.optString(SyncQueue.RECORD_ID))
            return parkEntry(target, entryId, entry, soupName, recordId, findRecordEntryId(target, soupName, recordId), error)
        }
        return SyncQueue.inTransaction(store, entry.optString(SyncQueue.SOUP_NAME)) {
            if (isGone(entryId)) return@inTransaction false
            val fresh = SyncQueue.readEntry(store, entryId) ?: return@inTransaction false
            for (e in listOf(entry, fresh)) {
                e.put(SyncQueue.LAST_ERROR, error)
                e.put(SyncQueue.ATTEMPTS, attempts)
                // Set on the snapshot by this run (an upsert was accepted but its id could not be resolved)
                if (entry.optBoolean(SyncQueue.ACCEPTED_UNRESOLVED)) e.put(SyncQueue.ACCEPTED_UNRESOLVED, true)
            }
            if (entry.optBoolean(SyncQueue.ACCEPTED_UNRESOLVED)) beforeAcceptanceWrite?.invoke()
            updateOrThrow(SyncQueue.QUEUE_SOUP, fresh, entryId)
            true
        }
    }

    /** Marks the entry as accepted by the server whose record could not be identified (no attempt counted) */
    private fun persistAcceptance(entryId: Long, entry: JSONObject, error: String) {
        if (isGone(entryId)) return
        SyncQueue.inTransaction(store, entry.optString(SyncQueue.SOUP_NAME)) {
            if (isGone(entryId)) return@inTransaction false
            val fresh = SyncQueue.readEntry(store, entryId) ?: return@inTransaction false
            fresh.put(SyncQueue.LAST_ERROR, error)
            fresh.put(SyncQueue.ACCEPTED_UNRESOLVED, true)
            beforeAcceptanceWrite?.invoke()
            updateOrThrow(SyncQueue.QUEUE_SOUP, fresh, entryId)
            true
        }
    }

    /** Safety net: maps the id of a record created (or re-created) earlier in this run, unknown ids are kept */
    private fun mapId(soupName: String, id: String): String = idMap[soupName to id] ?: id

    /** Same for a reference to a record, whatever its soup */
    private fun mapRef(id: String): String = refMap[id] ?: id

    @Throws(JSONException::class)
    private fun mapChanges(changes: JSONObject, externalIdField: String? = null): JSONObject {
        val mapped = JSONObject(changes.toString())
        for (key in mapped.keys().asSequence().toList()) {
            val value = mapped.opt(key)
            // The external id of a CREATE that is the old server id of a re-created record stays on that value
            if (key == externalIdField && value is String && !SyncTarget.isLocalId(value)) continue
            if (value is String) {
                mapped.put(key, mapRef(value))
            }
        }
        return mapped
    }

    companion object {
        private const val TAG = "QueueSyncUpTask"
        private const val NOT_RECREATED_ERROR = "404 on update: not re-created, the record has other queue entries, has an external id, or references a queued or unsent record"
        private const val NO_FIELDLIST_ERROR = "404 on update: no fieldlist to re-create the record"
        private const val CONFLICT_ERROR = "Server record changed since the last sync down"
        private const val DELETED_ERROR = "Server record was deleted"

        /** Answer for the lookup of an upsert the app discarded meanwhile: it blocks nothing and is not cached */
        private val DESTINATION_OF_DISCARDED = QueueSyncUpTarget.Destination(QueueSyncUpTarget.DestinationKind.NOT_FOUND)

        /** Test hook: called when a batch has been built, before its lookups and its requests */
        @Volatile
        internal var afterBatchBuilt: (() -> Unit)? = null

        /** Test hook: called when a dependant has been decided to be parked, right before the transaction that writes it */
        @Volatile
        internal var beforeParkWrite: (() -> Unit)? = null

        /** Test hook: runs after a lookup outcome was validated and right before it is saved */
        @Volatile
        internal var beforeLookupOutcomeWrite: (() -> Unit)? = null

        /** Test hook: called once the replay has read the queue (see [replayQueue]), before it replays anything */
        @Volatile
        internal var afterQueueRead: (() -> Unit)? = null

        /** Test seam: called with (soup, record id) before a lookup field of another record's row is rewritten after a CREATE */
        /** Test hook: called before a CREATE is marked in flight (after the entry was read) */
        @Volatile
        internal var beforeInFlightMark: (() -> Unit)? = null

        internal var beforeRowRemapWrite: ((String, String) -> Unit)? = null

        /** Test hook: called before the marker of a CREATE the server accepted without a usable id is written */
        @Volatile
        internal var beforeAcceptanceWrite: (() -> Unit)? = null

        private val locks = ConcurrentHashMap<String, ReentrantLock>()

        /**
         * The lock of a store (by database path): queue syncs of different sync managers on the same
         * store must not replay the same entry at the same time.
         */
        internal fun lockFor(store: SmartStore): ReentrantLock =
            locks.getOrPut(store.database.path) { ReentrantLock() }
    }
}
