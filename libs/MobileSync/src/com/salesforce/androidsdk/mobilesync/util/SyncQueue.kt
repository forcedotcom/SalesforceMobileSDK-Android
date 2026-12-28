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
package com.salesforce.androidsdk.mobilesync.util

import android.database.SQLException
import com.salesforce.androidsdk.mobilesync.manager.SyncManager.MobileSyncException
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.smartstore.store.IndexSpec
import com.salesforce.androidsdk.smartstore.store.QuerySpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import com.salesforce.androidsdk.smartstore.store.SmartStore.SmartStoreException
import org.json.JSONException
import org.json.JSONObject

/**
 * The sync-up change queue: an ordered list of local changes (one entry per change) kept in the
 * [QUEUE_SOUP] soup of a store, and the helpers that write to it.
 *
 * Entries are appended by the local write API of [com.salesforce.androidsdk.mobilesync.manager.SyncManager]
 * (`createLocal`, `updateLocal`, `deleteLocal`), in the same SmartStore transaction as the record write.
 * Entries are ordered by their numeric [SEQUENCE].
 */
object SyncQueue {

    /** Name of the queue soup (one per store) */
    const val QUEUE_SOUP = "mobilesync_queue"

    // Entry fields
    const val SEQUENCE = "sequence"
    const val SOUP_NAME = "soupName"
    const val RECORD_ID = "recordId"
    const val SOBJECT_TYPE = "sobjectType"
    const val KIND = "kind"
    const val CHANGES = "changes"

    /**
     * Names of the top-level `changes` fields whose value is a BigDecimal or BigInteger that the JSON
     * persistence does not give back exactly (it comes back as a Long or a Double). The values themselves
     * are left as they are; replay uses the list to refuse such a value as an external id. Absent if none.
     */
    const val IMPRECISE_FIELDS = "impreciseFields"

    /** Set on a CREATE whose external id value was a local id when it was written: it stays a plain create after the id is remapped */
    const val PLAIN_CREATE = "plainCreate"
    /** `changes` fields of a CREATE whose local id value was replaced by the server id of a record saved by a sync down */
    internal const val LOCAL_ID_FIELDS = "localIdFields"

    /** Set on a CREATE whose upsert the server accepted (204) without the record being identified: a DELETE of the record must not discard it as "never sent" */
    const val ACCEPTED_UNRESOLVED = "acceptedUnresolved"

    /**
     * Set (true) by the retry of the inspection API on the entries given to it: the entry is sent without the
     * conflict check (it would conflict again forever). Absent means false; removed with the entry on success.
     */
    const val SKIP_CONFLICT_CHECK = "skipConflictCheck"

    /** Reserved, never written by the write API yet */
    const val BASE = "base"
    const val STATUS = "status"
    const val LAST_ERROR = "lastError"
    const val ATTEMPTS = "attempts"

    /**
     * Local id of the parent of a queued CREATE, written by createLocal with a LocalParent (and read by replay,
     * which remaps it and parks the entry while the parent is blocked). Never written for UPDATE or DELETE entries.
     */
    const val PARENT_REF = "parentRef"

    /** Index specs of the queue soup: the single source of truth for registration and validation */
    private val INDEX_SPECS = listOf(
        IndexSpec(SEQUENCE, SmartStore.Type.integer),
        IndexSpec(SOUP_NAME, SmartStore.Type.string),
        IndexSpec(RECORD_ID, SmartStore.Type.string),
        IndexSpec(SOBJECT_TYPE, SmartStore.Type.string),
        IndexSpec(KIND, SmartStore.Type.string),
        IndexSpec(CHANGES, SmartStore.Type.json1),
        IndexSpec(BASE, SmartStore.Type.json1),
        IndexSpec(STATUS, SmartStore.Type.string),
        IndexSpec(LAST_ERROR, SmartStore.Type.json1),
        IndexSpec(ATTEMPTS, SmartStore.Type.integer),
        IndexSpec(PARENT_REF, SmartStore.Type.string),
    )

    /** Id field of the records in record soups */
    private const val ID_FIELD = Constants.ID

    /** Fields that can never be part of the changes of a queue entry */
    private val INTERNAL_FIELDS = setOf(
        ID_FIELD,
        Constants.ATTRIBUTES,
        SyncTarget.LOCAL,
        SyncTarget.LOCALLY_CREATED,
        SyncTarget.LOCALLY_UPDATED,
        SyncTarget.LOCALLY_DELETED,
        SyncTarget.LAST_ERROR,
        SyncTarget.SYNC_ID,
        "__display__",
    )

    /** Kind of change recorded by a queue entry */
    enum class Kind { CREATE, UPDATE, DELETE }

    /** Status of a queue entry */
    enum class Status { PENDING, PARKED }

    /**
     * Registers the queue soup if it does not exist yet.
     * If it exists but its index specs differ from the expected ones (different paths or types),
     * it is altered and re-indexed.
     *
     * @param store The store that gets the queue soup
     * @throws MobileSyncException if the soup could not be altered
     */
    @Throws(MobileSyncException::class)
    @JvmStatic
    fun setupQueueSoupIfNeeded(store: SmartStore) {
        val exists = store.hasSoup(QUEUE_SOUP)
        if (exists && hasExpectedIndexSpecs(store)) {
            return
        }
        val indexSpecs = INDEX_SPECS.toTypedArray()
        try {
            if (exists) {
                store.alterSoup(QUEUE_SOUP, indexSpecs, true)
            } else {
                store.registerSoup(QUEUE_SOUP, indexSpecs)
            }
        } catch (e: JSONException) {
            throw MobileSyncException(cause = e)
        }
    }

    private fun hasExpectedIndexSpecs(store: SmartStore): Boolean =
        store.getSoupIndexSpecs(QUEUE_SOUP).map { it.path to it.type }.toSet() ==
            INDEX_SPECS.map { it.path to it.type }.toSet()

    // region Local write API (called by SyncManager)
    // onSoupChecked runs once the soup checks passed, before anything else is validated or written

    /** Generates the local ids of records created without an id (replaceable by tests to force collisions) */
    internal var localIdGenerator: () -> String = { SyncTarget.createLocalId() }

    internal fun createLocal(
        store: SmartStore,
        soupName: String,
        record: JSONObject,
        parent: LocalParent? = null,
        onSoupChecked: () -> Unit = {},
    ): JSONObject {
        checkRecordSoup(store, soupName)
        onSoupChecked()
        // Checked on the caller's values: the copy below goes through JSON text and loses them
        val imprecise = impreciseFields(record)
        val copy = deepCopy(record, "Record")
        for (key in copy.keys()) {
            if (key.startsWith("_soup")) {
                throw MobileSyncException("Record cannot contain the SmartStore field $key")
            }
        }
        val sobjectType = objectType(copy)
        if (sobjectType == null) {
            throw MobileSyncException("Record must have ${Constants.SOBJECT_TYPE}")
        }
        val givenId = if (copy.isNull(ID_FIELD)) null else copy.get(ID_FIELD)
        if (givenId != null && (givenId !is String || !SyncTarget.isLocalId(givenId))) {
            throw MobileSyncException("createLocal only accepts a local id, got: $givenId")
        }
        val changes = JSONObject()
        for (key in copy.keys()) {
            if (key !in INTERNAL_FIELDS) {
                changes.put(key, copy.get(key))
            }
        }
        return inTransaction(store, soupName) {
            val id = if (givenId != null) {
                if (store.lookupSoupEntryId(soupName, ID_FIELD, givenId as String) != -1L) {
                    throw MobileSyncException("A record with id $givenId already exists in $soupName")
                }
                // Local ids are used as references between soups: they are unique in the whole store
                val otherSoup = soupsUsingId(store, soupName, givenId).firstOrNull()
                if (otherSoup != null) {
                    throw MobileSyncException("The id $givenId is already used in $otherSoup: local ids must be unique in the store")
                }
                givenId
            } else {
                // Same rules as for a given id: unused in this soup and in every other soup of the store
                var candidate = localIdGenerator()
                while (store.lookupSoupEntryId(soupName, ID_FIELD, candidate) != -1L ||
                    soupsUsingId(store, soupName, candidate).isNotEmpty()
                ) {
                    candidate = localIdGenerator()
                }
                candidate
            }
            val parentRef = if (parent != null) linkToParent(store, soupName, id, parent, copy, changes) else null
            copy.put(ID_FIELD, id)
            setFlags(copy, created = true, updated = false, deleted = false)
            copy.remove(SyncTarget.LAST_ERROR)
            val saved = store.create(soupName, copy, false)
                ?: throw MobileSyncException("Failed to create record in $soupName")
            appendEntry(store, soupName, id, sobjectType, Kind.CREATE, changes, imprecise, parentRef)
            saved
        }
    }

    /**
     * Returns the soups, other than [soupName], that have a record or a queue entry with the given
     * id, plus [soupName] itself when one of its queue entries has it (its row may be gone while the
     * CREATE is still queued: a replacement would be remapped with the old CREATE). The record of
     * [soupName] itself is checked by the caller.
     */
    internal fun soupsUsingId(store: SmartStore, soupName: String?, id: String): List<String> {
        val result = LinkedHashSet<String>()
        val sql = "SELECT DISTINCT {$QUEUE_SOUP:$SOUP_NAME} FROM {$QUEUE_SOUP} WHERE {$QUEUE_SOUP:$RECORD_ID} = '${sqlEscape(id)}'"
        // A store that never queued anything has no queue soup
        if (store.hasSoup(QUEUE_SOUP)) result.addAll(queryAll(store, sql) { row -> row.getString(0) })
        for (other in store.allSoupNames) {
            if (other != soupName && other != QUEUE_SOUP && store.hasIndexForPath(other, ID_FIELD) &&
                // A query, not lookupSoupEntryId: that one throws when several rows have the id
                store.query(QuerySpec.buildExactQuerySpec(other, ID_FIELD, id, null, null, 1), 0).length() > 0
            ) {
                result.add(other)
            }
        }
        return result.toList()
    }

    /** Default modification date field, written by sync down only: the baseline of the conflict check */
    private const val MODIFICATION_DATE_FIELD = "LastModifiedDate"

    internal fun updateLocal(
        store: SmartStore,
        soupName: String,
        id: String,
        changes: JSONObject,
        onSoupChecked: () -> Unit = {},
    ): JSONObject {
        // First, before the soup is registered or reindexed: nothing is written for a rejected call
        if (changes.has(MODIFICATION_DATE_FIELD)) {
            throw MobileSyncException("changes must not contain LastModifiedDate: the modification date is set by sync down")
        }
        checkRecordSoup(store, soupName)
        onSoupChecked()
        val imprecise = impreciseFields(changes)
        val changesCopy = deepCopy(changes, "Changes")
        if (changesCopy.length() == 0) {
            throw MobileSyncException("Changes cannot be empty")
        }
        for (key in changesCopy.keys()) {
            if (key in INTERNAL_FIELDS || key.startsWith("_soup")) {
                throw MobileSyncException("Changes cannot contain the internal field $key")
            }
        }
        return inTransaction(store, soupName) {
            val (entryId, record) = findRecord(store, soupName, id)
            for (key in changesCopy.keys()) {
                record.put(key, changesCopy.get(key))
            }
            record.put(SyncTarget.LOCAL, true)
            record.put(SyncTarget.LOCALLY_UPDATED, true)
            val saved = store.update(soupName, record, entryId, false)
                ?: throw MobileSyncException("Failed to update record $id in $soupName")
            appendEntry(store, soupName, id, objectType(record), Kind.UPDATE, changesCopy, imprecise)
            saved
        }
    }

    /**
     * Validates [parent] for the new record [id] and writes the link into [copy] and [changes]; returns the
     * `parentRef` of the CREATE entry (the id of the parent row as stored). Runs inside the transaction.
     */
    private fun linkToParent(store: SmartStore, soupName: String, id: String, parent: LocalParent, copy: JSONObject, changes: JSONObject): String {
        if (!store.hasSoup(parent.soupName)) {
            throw MobileSyncException("Parent soup ${parent.soupName} does not exist")
        }
        if (!store.hasIndexForPath(parent.soupName, ID_FIELD)) {
            throw MobileSyncException("Parent soup ${parent.soupName} must have an index on $ID_FIELD")
        }
        val field = parent.referenceField
        if (field.isEmpty() || field in INTERNAL_FIELDS || field.startsWith("_soup") || field.contains('.') ||
            field == MODIFICATION_DATE_FIELD
        ) {
            throw MobileSyncException("Invalid reference field: '$field'")
        }
        val parentEntryId = store.lookupSoupEntryId(parent.soupName, ID_FIELD, parent.id)
        if (parentEntryId == -1L) {
            throw MobileSyncException("Parent ${parent.id} does not exist in ${parent.soupName}")
        }
        val parentRow = store.retrieve(parent.soupName, parentEntryId).optJSONObject(0)
            ?: throw MobileSyncException("Parent ${parent.id} could not be read from ${parent.soupName}")
        if (parentRow.optBoolean(SyncTarget.LOCALLY_DELETED, false)) {
            throw MobileSyncException("Parent ${parent.id} in ${parent.soupName} is deleted")
        }
        if (SyncTarget.isLocalId(parent.id) &&
            entriesAfter(store, parent.soupName, parent.id, -1).none { it.optString(KIND) == Kind.CREATE.name }
        ) {
            throw MobileSyncException("Parent ${parent.id} in ${parent.soupName} has no queued create")
        }
        if (id == parent.id) {
            throw MobileSyncException("A record cannot be its own parent: $id")
        }
        val current = if (copy.isNull(field)) null else copy.get(field)
        if (current != null && current != parent.id) {
            throw MobileSyncException("Record has $field = $current, which differs from the parent id ${parent.id}")
        }
        copy.put(field, parent.id)
        changes.put(field, parent.id)
        return parentRow.optString(ID_FIELD, parent.id)
    }

    /**
     * Deletes a record. An unsent record (local id, queued CREATE) is removed with its `parentRef` descendants, if any,
     * and all their queue entries, without a request, unless the CREATE of one of them is in flight (its request was
     * sent and the answer is not processed yet: the record may exist on the server); any other record is flagged as
     * deleted and a DELETE entry is queued.
     */
    internal fun deleteLocal(store: SmartStore, soupName: String, id: String, onSoupChecked: () -> Unit = {}): JSONObject {
        checkRecordSoup(store, soupName)
        onSoupChecked()
        return inTransaction(store, soupName) {
            val (entryId, record) = findRecord(store, soupName, id)
            val tree = unsentTree(store, soupName, id)
            if (tree != null) {
                for ((treeSoup, treeId) in tree) {
                    deleteEntriesForRecord(store, treeSoup, treeId)
                }
                for ((treeSoup, treeId) in tree) {
                    if (store.hasSoup(treeSoup) && store.hasIndexForPath(treeSoup, ID_FIELD)) {
                        val rowId = store.lookupSoupEntryId(treeSoup, ID_FIELD, treeId)
                        if (rowId != -1L) store.delete(treeSoup, rowId)
                    }
                }
                record
            } else {
                record.put(SyncTarget.LOCAL, true)
                record.put(SyncTarget.LOCALLY_DELETED, true)
                val saved = store.update(soupName, record, entryId, false)
                    ?: throw MobileSyncException("Failed to delete record $id in $soupName")
                appendEntry(store, soupName, id, objectType(record), Kind.DELETE, null)
                saved
            }
        }
    }

    /**
     * Returns the (soup, id) of the record and its `parentRef` descendants when the record is unsent (local id,
     * queued CREATE, not acceptedUnresolved) and the whole tree can safely be removed, else null.
     */
    private fun unsentTree(store: SmartStore, soupName: String, id: String): List<Pair<String, String>>? {
        if (!SyncTarget.isLocalId(id)) return null
        val own = entriesAfter(store, soupName, id, -1)
        val create = own.firstOrNull { it.optString(KIND) == Kind.CREATE.name } ?: return null
        if (create.optBoolean(ACCEPTED_UNRESOLVED, false)) return null
        if (isInFlight(store, soupName, id)) return null
        val result = ArrayList<Pair<String, String>>()
        result.add(soupName to id)
        var next = 0
        while (next < result.size) {
            val parentId = result[next++].second
            val where = "{$QUEUE_SOUP:$PARENT_REF} = '${sqlEscape(parentId)}' AND {$QUEUE_SOUP:$KIND} = '${Kind.CREATE.name}'"
            for (child in queryBySequence(store, SOUP_COLUMN, where, ::soupRow)) {
                if (child.optBoolean(ACCEPTED_UNRESOLVED, false)) return null
                val node = child.getString(SOUP_NAME) to child.getString(RECORD_ID)
                if (isInFlight(store, node.first, node.second)) return null
                if (node !in result) result.add(node)
            }
        }
        for ((treeSoup, treeId) in result) {
            // A local id used in several soups is ambiguous: keep today's behavior
            if (soupsUsingId(store, treeSoup, treeId).any { it != treeSoup }) return null
        }
        return result
    }

    // endregion

    // region In-flight CREATEs

    /**
     * CREATEs whose request was sent and whose answer is not processed yet, per store (by database path), as
     * "soup NUL record id". In memory only: after a process death between the send and the answer nothing is
     * left, which is the same window as an accepted CREATE whose answer was lost.
     */
    private val inFlightCreates = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    private fun inFlightKey(soupName: String, recordId: String) = "$soupName\u0000$recordId"

    internal fun isInFlight(store: SmartStore, soupName: String, recordId: String): Boolean =
        inFlightCreates[store.database.path]?.contains(inFlightKey(soupName, recordId)) == true

    /**
     * Marks the CREATE of a record as in flight, right before its request is sent. Done under the monitor of
     * the database, like [inTransaction], with the entry read again: a [deleteLocal] that ran before removed the
     * entry (false is returned: nothing must be sent), one that runs after sees the mark.
     */
    internal fun markInFlight(store: SmartStore, entryId: Long, soupName: String, recordId: String): Boolean =
        synchronized(store.database) {
            val entry = readEntry(store, entryId)
            if (entry == null || entry.optString(STATUS) != Status.PENDING.name) return false
            val key = inFlightKey(soupName, recordId)
            inFlightCreates.compute(store.database.path!!) { _, set ->
                (set ?: java.util.concurrent.ConcurrentHashMap.newKeySet<String>()).also { it.add(key) }
            }
            true
        }

    /** Clears the mark of [markInFlight], whatever the outcome of the request (idempotent; drops the empty bucket of the store) */
    internal fun clearInFlight(store: SmartStore, soupName: String, recordId: String) {
        val key = inFlightKey(soupName, recordId)
        inFlightCreates.computeIfPresent(store.database.path!!) { _, set ->
            set.remove(key)
            if (set.isEmpty()) null else set
        }
    }

    // endregion

    // region Replay support (used by QueueSyncUpTask)

    /** Page size of the queries reading the queue (the default page size of smart queries is capped) */
    internal var queryPageSize = 2000

    /** Test hook: called after each page of [queryBySequence] is read */
    @Volatile
    internal var afterPageRead: (() -> Unit)? = null

    /** Characters allowed in a local id for the LIKE pre-filter of [findPendingEntriesReferencing] */
    private val SIMPLE_ID = Regex("[A-Za-z0-9_-]+")

    /**
     * Returns the soup entry ids of the entries with status [Status.PENDING], ordered by [SEQUENCE].
     * Parked entries are skipped.
     */
    @Throws(JSONException::class)
    internal fun pendingEntryIds(store: SmartStore): List<Long> {
        return queryBySequence(store, "{$QUEUE_SOUP:${SmartStore.SOUP_ENTRY_ID}}", "{$QUEUE_SOUP:$STATUS} = '${Status.PENDING.name}'") { row -> row.getLong(0) }
    }

    /** Returns the entry stored under [entryId], or null if it does not exist anymore */
    @Throws(JSONException::class)
    internal fun readEntry(store: SmartStore, entryId: Long): JSONObject? =
        store.retrieve(QUEUE_SOUP, entryId).optJSONObject(0)

    /**
     * Returns the kinds of the other entries of a record: every entry for ([soupName], [recordId])
     * except [excludeEntryId] (the entry just replayed), whatever its sequence and status. An earlier
     * failed entry is an unsent edit too, and a parked one is still waiting for the app.
     */
    @Throws(JSONException::class)
    internal fun otherEntryKinds(store: SmartStore, soupName: String, recordId: String, excludeEntryId: Long): Set<Kind> {
        val sql = "SELECT DISTINCT {$QUEUE_SOUP:$KIND} FROM {$QUEUE_SOUP} " +
            "WHERE {$QUEUE_SOUP:$SOUP_NAME} = '${sqlEscape(soupName)}' " +
            "AND {$QUEUE_SOUP:$RECORD_ID} = '${sqlEscape(recordId)}' " +
            "AND {$QUEUE_SOUP:${SmartStore.SOUP_ENTRY_ID}} != $excludeEntryId"
        return queryAll(store, sql) { row -> Kind.valueOf(row.getString(0)) }.toSet()
    }

    /** Returns the entries (any status) for the record queued after [sequence], ordered by sequence */
    @Throws(JSONException::class)
    internal fun entriesAfter(store: SmartStore, soupName: String, recordId: String, sequence: Long): List<JSONObject> {
        val where = "{$QUEUE_SOUP:$SOUP_NAME} = '${sqlEscape(soupName)}' " +
            "AND {$QUEUE_SOUP:$RECORD_ID} = '${sqlEscape(recordId)}' AND {$QUEUE_SOUP:$SEQUENCE} > $sequence"
        return queryBySequence(store, SOUP_COLUMN, where, ::soupRow)
    }

    /** Points the entries (any status) of the record [fromId] of the soup to [toId]: only their `recordId` changes */
    @Throws(JSONException::class)
    internal fun renameRecordId(store: SmartStore, soupName: String, fromId: String, toId: String) {
        for (e in entriesAfter(store, soupName, fromId, -1)) {
            e.put(RECORD_ID, toId)
            store.update(QUEUE_SOUP, e, e.getLong(SmartStore.SOUP_ENTRY_ID))
                ?: throw IllegalStateException("Failed to update queue entry")
        }
    }

    /** Deletes every entry (any status) for the record */
    @Throws(JSONException::class)
    internal fun deleteEntriesForRecord(store: SmartStore, soupName: String, recordId: String) {
        val sql = "SELECT {$QUEUE_SOUP:${SmartStore.SOUP_ENTRY_ID}} FROM {$QUEUE_SOUP} " +
            "WHERE {$QUEUE_SOUP:$SOUP_NAME} = '${sqlEscape(soupName)}' " +
            "AND {$QUEUE_SOUP:$RECORD_ID} = '${sqlEscape(recordId)}'"
        for (id in queryAll(store, sql) { row -> row.getLong(0) }) {
            store.delete(QUEUE_SOUP, id)
        }
    }

    /**
     * Returns the entries (any status, a parked entry still holds the id and must be remapped too) that
     * may reference [id] (as `recordId`, `parentRef` or a value of `changes`). [id] is a local id, or the
     * old server id of a record that was re-created. The result can contain entries that do not reference
     * it: callers check.
     */
    @Throws(JSONException::class)
    internal fun findEntriesReferencing(store: SmartStore, id: String): List<JSONObject> {
        // The raw JSON of an id made of simple characters appears verbatim in the entry, so a LIKE
        // narrows the scan (`_` in the pattern is a wildcard, which can only widen the result)
        val where = if (SIMPLE_ID.matches(id)) "{$QUEUE_SOUP:_soup} LIKE '%$id%'" else null
        return queryBySequence(store, SOUP_COLUMN, where, ::soupRow)
    }

    /** The record ids of all the queue entries (any soup, any status) */
    @Throws(JSONException::class)
    internal fun queuedRecordIds(store: SmartStore): Set<String> {
        if (!store.hasSoup(QUEUE_SOUP)) return emptySet()
        return queryBySequence(store, "{$QUEUE_SOUP:$RECORD_ID}", null) { row -> row.getString(0) }.toSet()
    }

    /** Returns the soup entry ids of the entries that exist right now, whatever their status (one read of the queue) */
    @Throws(JSONException::class)
    internal fun existingEntryIds(store: SmartStore): Set<Long> =
        queryBySequence(store, "{$QUEUE_SOUP:${SmartStore.SOUP_ENTRY_ID}}", null) { row -> row.getLong(0) }.toSet()

    /** Returns the soup entry ids of the entries that are [Status.PARKED] right now */
    @Throws(JSONException::class)
    internal fun parkedEntryIds(store: SmartStore): Set<Long> =
        queryBySequence(store, "{$QUEUE_SOUP:${SmartStore.SOUP_ENTRY_ID}}", "{$QUEUE_SOUP:$STATUS} = '${Status.PARKED.name}'") { row -> row.getLong(0) }.toSet()

    /** Returns the entries with status [Status.PARKED], ordered by [SEQUENCE] */
    @Throws(JSONException::class)
    internal fun parkedEntries(store: SmartStore): List<JSONObject> {
        return queryBySequence(store, SOUP_COLUMN, "{$QUEUE_SOUP:$STATUS} = '${Status.PARKED.name}'", ::soupRow)
    }

    /**
     * The pending entry ids and the parked entries (both in sequence order), from ONE query: two reads could
     * miss an entry that the inspection API retries between them (in neither list, so a newer entry of its
     * record would be sent first).
     */
    @Throws(JSONException::class)
    internal fun snapshot(store: SmartStore): Pair<List<Long>, List<JSONObject>> {
        val pending = ArrayList<Long>()
        val parked = ArrayList<JSONObject>()
        for (entry in queryBySequence(store, SOUP_COLUMN, null, ::soupRow)) {
            when (entry.optString(STATUS)) {
                Status.PENDING.name -> pending.add(entry.getLong(SmartStore.SOUP_ENTRY_ID))
                Status.PARKED.name -> parked.add(entry)
            }
        }
        return pending to parked
    }

    /** Returns the [Status.PENDING] entries with a sequence higher than [sequence], ordered by sequence */
    @Throws(JSONException::class)
    internal fun pendingEntriesAfter(store: SmartStore, sequence: Long): List<JSONObject> {
        val where = "{$QUEUE_SOUP:$STATUS} = '${Status.PENDING.name}' AND {$QUEUE_SOUP:$SEQUENCE} > $sequence"
        return queryBySequence(store, SOUP_COLUMN, where, ::soupRow)
    }

    /**
     * Returns the entries (any status) of [entries] that depend on the entry [roots] (same rules as the parking
     * of dependants, minus the ones that need a request): a later entry for the same record, for the same server
     * id in another soup, or pointing to such a record (`parentRef` or a top-level value of `changes`), and, in
     * turn, the entries that depend on those. The roots are part of the result. [entries] are in `sequence` order.
     * A dependant through the external id of an upsert is not found: it needs the target.
     */
    private fun closureOf(entries: List<JSONObject>, roots: Set<Long>): List<JSONObject> {
        val blockedRecords = HashSet<Pair<String, String>>()
        val blockedTypedIds = HashSet<Pair<String, String>>()
        val blockedIds = HashSet<String>()
        val result = ArrayList<JSONObject>()
        for (entry in entries) {
            val soupName = entry.optString(SOUP_NAME)
            val recordId = entry.optString(RECORD_ID)
            val sobjectType = entry.optString(SOBJECT_TYPE)
            val key = orderKey(recordId)
            val isRoot = entry.optLong(SEQUENCE) in roots
            val changes = entry.optJSONObject(CHANGES)
            val sameRecord = if (SyncTarget.isLocalId(recordId)) {
                (soupName to recordId) in blockedRecords
            } else {
                (sobjectType to key) in blockedTypedIds || (soupName to recordId) in blockedRecords ||
                    (sobjectType.isEmpty() && key in blockedIds)
            }
            val refersToBlocked = orderKey(entry.optString(PARENT_REF)) in blockedIds ||
                (changes != null && changes.keys().asSequence().any { (changes.opt(it) as? String)?.let(::orderKey) in blockedIds })
            val dependant = !isRoot && (sameRecord || refersToBlocked)
            if (isRoot || dependant) {
                result.add(entry)
                if (recordId.isNotEmpty()) {
                    blockedTypedIds.add(sobjectType to key)
                    blockedRecords.add(soupName to recordId)
                    blockedIds.add(key)
                }
            }
        }
        return result
    }

    /** The 15- and 18-character forms of a server id are one record: compared on the first 15 characters */
    private fun orderKey(id: String): String =
        if (id.length == 18 && !SyncTarget.isLocalId(id)) id.substring(0, 15) else id

    /**
     * Reads the entries for the given sequences, which must all be [Status.PARKED], and returns them with their
     * closure (see [closureOf]) over every entry of the queue. Nothing is written.
     *
     * @throws MobileSyncException if a sequence is not a parked entry
     */
    private fun parkedClosure(store: SmartStore, sequences: Collection<Long>): List<JSONObject> {
        val all = allEntries(store)
        val bySequence = all.associateBy { it.optLong(SEQUENCE) }
        for (sequence in sequences) {
            val entry = bySequence[sequence] ?: throw MobileSyncException("No queue entry with sequence $sequence")
            if (entry.optString(STATUS) != Status.PARKED.name) {
                throw MobileSyncException("Queue entry $sequence is not parked (status ${entry.optString(STATUS)})")
            }
        }
        return closureOf(all, sequences.toSet())
    }

    /** Returns every entry of the queue, ordered by [SEQUENCE] */
    @Throws(JSONException::class)
    private fun allEntries(store: SmartStore): List<JSONObject> {
        return queryBySequence(store, SOUP_COLUMN, null, ::soupRow)
    }

    /**
     * Retry of the inspection API: puts the parked entries [sequences] and their parked dependants back to
     * [Status.PENDING] with `attempts` 0 (`lastError` is kept until the next failure), and marks the given entries
     * [SKIP_CONFLICT_CHECK]. One transaction; an invalid sequence changes nothing.
     *
     * @throws MobileSyncException if a sequence is not a parked entry
     */
    internal fun retry(store: SmartStore, sequences: List<Long>) {
        if (sequences.isEmpty()) return
        inTransaction(store, QUEUE_SOUP) {
            if (!store.hasSoup(QUEUE_SOUP)) throw MobileSyncException("No queue entry with sequence ${sequences.first()}")
            val given = sequences.toSet()
            for (entry in parkedClosure(store, given)) {
                if (entry.optString(STATUS) != Status.PARKED.name) continue
                entry.put(STATUS, Status.PENDING.name)
                entry.put(ATTEMPTS, 0)
                if (entry.optLong(SEQUENCE) in given) entry.put(SKIP_CONFLICT_CHECK, true)
                store.update(QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID), false)
                    ?: throw MobileSyncException("Failed to update entry ${entry.optLong(SEQUENCE)} of $QUEUE_SOUP")
            }
        }
    }

    /**
     * Discard of the inspection API: removes the parked entries [sequences] and all their dependants (any
     * status). A record whose CREATE entry was removed is deleted from its soup; any other record left without
     * entries gets its dirty flags and `__last_error__` cleared (its values stay). One transaction; an invalid
     * sequence changes nothing.
     *
     * @throws MobileSyncException if a sequence is not a parked entry
     */
    internal fun discard(store: SmartStore, sequences: List<Long>) {
        if (sequences.isEmpty()) return
        inTransaction(store, QUEUE_SOUP) {
            if (!store.hasSoup(QUEUE_SOUP)) throw MobileSyncException("No queue entry with sequence ${sequences.first()}")
            val removed = parkedClosure(store, sequences.toSet())
            val removedIds = removed.map { it.getLong(SmartStore.SOUP_ENTRY_ID) }.toSet()
            for (entryId in removedIds) store.delete(QUEUE_SOUP, arrayOf(entryId), false)
            val records = LinkedHashMap<Pair<String, String>, Boolean>() // (soup, id) to "its CREATE was removed"
            for (entry in removed) {
                val record = entry.optString(SOUP_NAME) to entry.optString(RECORD_ID)
                records[record] = records[record] == true || entry.optString(KIND) == Kind.CREATE.name
            }
            for ((record, created) in records) {
                val (soupName, id) = record
                if (!store.hasSoup(soupName) || !store.hasIndexForPath(soupName, ID_FIELD)) continue
                val rowId = store.lookupSoupEntryId(soupName, ID_FIELD, id)
                if (rowId == -1L) continue
                if (created) {
                    store.delete(soupName, arrayOf(rowId), false)
                } else if (entriesAfter(store, soupName, id, -1).isEmpty()) {
                    val row = store.retrieve(soupName, rowId).optJSONObject(0) ?: continue
                    row.put(SyncTarget.LOCAL, false)
                    row.put(SyncTarget.LOCALLY_CREATED, false)
                    row.put(SyncTarget.LOCALLY_UPDATED, false)
                    row.put(SyncTarget.LOCALLY_DELETED, false)
                    row.remove(SyncTarget.LAST_ERROR)
                    store.update(soupName, row, rowId, false)
                        ?: throw MobileSyncException("Failed to update record $id in $soupName")
                }
            }
        }
    }

    /**
     * Sets the status of the entries to [Status.PARKED] (status only: `lastError` and `attempts` are left
     * as they are), in one transaction. Not public API: the inspection API of a later story builds on it.
     */
    @Throws(JSONException::class)
    internal fun park(store: SmartStore, entryIds: Collection<Long>) = setStatus(store, entryIds, Status.PARKED)

    /** Puts the entries back to [Status.PENDING] (they are replayed in `sequence` order by the next run) */
    @Throws(JSONException::class)
    internal fun unpark(store: SmartStore, entryIds: Collection<Long>) = setStatus(store, entryIds, Status.PENDING)

    private fun setStatus(store: SmartStore, entryIds: Collection<Long>, status: Status) {
        inTransaction(store, QUEUE_SOUP) {
            for (entryId in entryIds) {
                val entry = readEntry(store, entryId) ?: continue
                entry.put(STATUS, status.name)
                store.update(QUEUE_SOUP, entry, entryId, false)
                    ?: throw MobileSyncException("Failed to update entry $entryId of $QUEUE_SOUP")
            }
        }
    }

    /** Number of ids per query of [dropEntries] */
    private const val DROP_CHUNK_SIZE = 500

    /**
     * Removes every entry (any status) of the records [ids] of soup [soupName], matched on soup name and
     * `recordId`. Called by the sync-down save paths for the ids they saved: the server version wins over
     * the queued edits. A CREATE entry keeps its local id until it succeeds, so it is matched only when a save passes that
     * local id (a sync down that replaces a locally created row found by another key, see [remapReferences]).
     *
     * Does nothing if the store has no queue soup. Meant to run inside the transaction of the save (a
     * nested transaction when called alone): the caller holds `synchronized(store.database)`.
     *
     * @param store The store holding the queue soup and the record soups
     * @param soupName Record soup of the saved records
     * @param ids Ids of the saved records
     */
    @Throws(JSONException::class)
    internal fun dropEntries(store: SmartStore, soupName: String, ids: Collection<String>) {
        if (ids.isEmpty() || !store.hasSoup(QUEUE_SOUP)) return
        for (chunk in ids.toSet().chunked(DROP_CHUNK_SIZE)) {
            val inList = chunk.joinToString(",") { "'${sqlEscape(it)}'" }
            val sql = "SELECT {$QUEUE_SOUP:${SmartStore.SOUP_ENTRY_ID}} FROM {$QUEUE_SOUP} " +
                "WHERE {$QUEUE_SOUP:$SOUP_NAME} = '${sqlEscape(soupName)}' AND {$QUEUE_SOUP:$RECORD_ID} IN ($inList)"
            for (entryId in queryAll(store, sql) { row -> row.getLong(0) }) {
                store.delete(QUEUE_SOUP, arrayOf(entryId), false)
            }
        }
    }

    /**
     * A sync down replaced the row of the local record [localId] (a created record, found by another key) by the
     * server record [serverId]; its own entries are dropped ([dropEntries]), the others that reference it
     * (`parentRef`, `changes` values, entries of other soups) are pointed to [serverId], as the success of its CREATE would.
     */
    @Throws(JSONException::class)
    internal fun remapReferences(store: SmartStore, soupName: String, localId: String, serverId: String) {
        if (!store.hasSoup(QUEUE_SOUP)) return
        for (entry in findEntriesReferencing(store, localId)) {
            if (entry.opt(SOUP_NAME) == soupName && entry.opt(RECORD_ID) == localId) continue
            val replacedFields = if (entry.optString(KIND) == Kind.CREATE.name) {
                entry.optJSONObject(CHANGES)?.keys()?.asSequence()?.filter { entry.optJSONObject(CHANGES)?.opt(it) == localId }?.toList().orEmpty()
            } else emptyList()
            if (replaceId(entry, soupName, localId, serverId)) {
                // A local id in the external id field means a plain create: it must not become an upsert on the server id
                if (replacedFields.isNotEmpty()) {
                    val fields = entry.optJSONArray(LOCAL_ID_FIELDS) ?: org.json.JSONArray().also { entry.put(LOCAL_ID_FIELDS, it) }
                    replacedFields.forEach { fields.put(it) }
                }
                store.update(QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID), false)
                    ?: throw SmartStore.SmartStoreException("Failed to update entry of $QUEUE_SOUP")
            }
        }
    }

    /**
     * Replaces [localId] by [serverId] in [entry]: `recordId` (only when the entry is for
     * [soupName], the soup of the record that was created), `parentRef`, and the top-level string
     * values of `changes` that are exactly [localId] (these are references to a record of any soup).
     *
     * [keepField] names a `changes` field that is left as it is, whatever its value (the external id field of a CREATE
     * when [localId] is the old server id of a re-created record: the upsert stays on the original value).
     *
     * @return true if the entry was modified
     */
    @Throws(JSONException::class)
    internal fun replaceId(entry: JSONObject, soupName: String, localId: String, serverId: String, keepField: String? = null): Boolean {
        var modified = false
        val fields = if (entry.opt(SOUP_NAME) == soupName) listOf(RECORD_ID, PARENT_REF) else listOf(PARENT_REF)
        for (field in fields) {
            if (entry.opt(field) == localId) {
                entry.put(field, serverId)
                modified = true
            }
        }
        val changes = entry.optJSONObject(CHANGES)
        if (changes != null) {
            for (key in changes.keys().asSequence().toList()) {
                if (key != keepField && changes.opt(key) == localId) {
                    changes.put(key, serverId)
                    modified = true
                }
            }
        }
        return modified
    }

    private const val SOUP_COLUMN = "{$QUEUE_SOUP:_soup}"

    private fun soupRow(row: org.json.JSONArray): JSONObject = row.get(0).let { if (it is JSONObject) it else JSONObject(it.toString()) }

    /**
     * Reads the rows of [select] matching [where] in [SEQUENCE] order, page by page with a keyset (`sequence > last
     * sequence read`) instead of offsets: an entry removed between two pages cannot shift the next page and make
     * the read skip an entry.
     */
    private fun <T> queryBySequence(store: SmartStore, select: String, where: String?, mapRow: (org.json.JSONArray) -> T): List<T> {
        val result = mutableListOf<T>()
        // One transaction (other threads see the queue before or after the whole read, never in between) and an
        // upper bound taken at the start (an entry appended by this thread between two pages is not read either):
        // the read is a snapshot of the queue as it was when it started
        synchronized(store.database) {
            store.beginTransaction()
            try {
                val maxRow = store.query(QuerySpec.buildSmartQuerySpec("SELECT MAX({$QUEUE_SOUP:$SEQUENCE}) FROM {$QUEUE_SOUP}", 1), 0).optJSONArray(0)
                // (a nested transaction that is not marked successful would roll back the enclosing one: no early return)
                val upper = if (maxRow == null || maxRow.isNull(0)) Long.MIN_VALUE else maxRow.getLong(0)
                var last = Long.MIN_VALUE
                while (true) {
                    val sql = "SELECT $select, {$QUEUE_SOUP:$SEQUENCE} FROM {$QUEUE_SOUP} WHERE " +
                        (if (where != null) "($where) AND " else "") +
                        "{$QUEUE_SOUP:$SEQUENCE} > $last AND {$QUEUE_SOUP:$SEQUENCE} <= $upper ORDER BY {$QUEUE_SOUP:$SEQUENCE} ASC"
                    val rows = store.query(QuerySpec.buildSmartQuerySpec(sql, queryPageSize), 0)
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONArray(i)
                        result.add(mapRow(row))
                        last = row.getLong(row.length() - 1)
                    }
                    afterPageRead?.invoke()
                    if (rows.length() < queryPageSize) break
                }
                store.setTransactionSuccessful()
            } finally {
                store.endTransaction()
            }
        }
        return result
    }

    private fun <T> queryAll(store: SmartStore, sql: String, mapRow: (org.json.JSONArray) -> T): List<T> {
        val result = mutableListOf<T>()
        var page = 0
        while (true) {
            val rows = store.query(QuerySpec.buildSmartQuerySpec(sql, queryPageSize), page)
            for (i in 0 until rows.length()) {
                result.add(mapRow(rows.getJSONArray(i)))
            }
            if (rows.length() < queryPageSize) break
            page++
        }
        return result
    }

    private fun sqlEscape(value: String): String = value.replace("'", "''")

    // endregion

    private fun setFlags(record: JSONObject, created: Boolean, updated: Boolean, deleted: Boolean) {
        record.put(SyncTarget.LOCAL, true)
        record.put(SyncTarget.LOCALLY_CREATED, created)
        record.put(SyncTarget.LOCALLY_UPDATED, updated)
        record.put(SyncTarget.LOCALLY_DELETED, deleted)
    }

    private fun objectType(record: JSONObject): String? =
        (record.optJSONObject(Constants.ATTRIBUTES)?.opt(Constants.LTYPE) as? String)?.takeIf { it.isNotEmpty() }

    /**
     * Deep-copies [source] through its JSON text. `toString()` returns null (it does not throw) when
     * nested content cannot be serialized, e.g. a boxed NaN inside an array.
     */
    private fun deepCopy(source: JSONObject, what: String): JSONObject {
        val text = source.toString() ?: throw MobileSyncException("$what cannot be serialized to JSON")
        return try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw MobileSyncException("$what cannot be serialized to JSON", e)
        }
    }

    /**
     * Checks done before the transaction: the record soup exists and indexes the id field, and the
     * queue soup is (re-)registered, since a cached sync manager does not do it again after an app
     * dropped all soups.
     */
    private fun checkRecordSoup(store: SmartStore, soupName: String) {
        if (!store.hasSoup(soupName)) {
            throw MobileSyncException("Soup $soupName does not exist")
        }
        if (!store.hasIndexForPath(soupName, ID_FIELD)) {
            throw MobileSyncException("Soup $soupName must have an index on $ID_FIELD")
        }
        setupQueueSoupIfNeeded(store)
    }

    /** Returns the soup entry id and the stored record, failing if it is missing or already deleted */
    private fun findRecord(store: SmartStore, soupName: String, id: String): Pair<Long, JSONObject> {
        val entryId = store.lookupSoupEntryId(soupName, ID_FIELD, id)
        if (entryId == -1L) {
            throw MobileSyncException("Record $id does not exist in $soupName")
        }
        val record = store.retrieve(soupName, entryId).optJSONObject(0)
            ?: throw MobileSyncException("Record $id could not be read from $soupName")
        if (record.optBoolean(SyncTarget.LOCALLY_DELETED, false)) {
            throw MobileSyncException("Record $id in $soupName is already deleted")
        }
        // Checked before anything is written: an entry without sobjectType could never be replayed
        if (objectType(record) == null) {
            throw MobileSyncException("Record $id in $soupName has no ${Constants.SOBJECT_TYPE}")
        }
        return Pair(entryId, record)
    }

    /**
     * The top-level fields of [changes] (the caller's own object, before any JSON copy) holding a BigDecimal or BigInteger that does not survive the JSON
     * persistence (text written, then read back as a Long or a Double): checked here, before the loss.
     */
    private fun impreciseFields(changes: JSONObject): org.json.JSONArray {
        val result = org.json.JSONArray()
        for (key in changes.keys()) {
            val value = changes.opt(key)
            val exact = when (value) {
                is java.math.BigDecimal -> value
                is java.math.BigInteger -> java.math.BigDecimal(value)
                else -> continue
            }
            val back = JSONObject("{\"v\":$value}").get("v")
            val persisted = try {
                java.math.BigDecimal(back.toString())
            } catch (e: NumberFormatException) {
                null // read back as a string or something else: not the same number
            }
            if (persisted == null || persisted.compareTo(exact) != 0) result.put(key)
        }
        return result
    }

    private fun appendEntry(
        store: SmartStore,
        soupName: String,
        recordId: String,
        sobjectType: String?,
        kind: Kind,
        changes: JSONObject?,
        imprecise: org.json.JSONArray? = null,
        parentRef: String? = null,
    ) {
        val entry = JSONObject().apply {
            put(SEQUENCE, 0L) // replaced by the soup entry id below
            put(SOUP_NAME, soupName)
            put(RECORD_ID, recordId)
            sobjectType?.let { put(SOBJECT_TYPE, it) }
            put(KIND, kind.name)
            parentRef?.let { put(PARENT_REF, it) }
            changes?.let { put(CHANGES, it) }
            imprecise?.takeIf { it.length() > 0 }?.let { put(IMPRECISE_FIELDS, it) }
            put(STATUS, Status.PENDING.name)
            put(ATTEMPTS, 0)
        }
        // The sequence is the soup entry id: it comes from an AUTOINCREMENT column, so it only grows and is never
        // reused, even after the queue drains (a stale sequence of the app can not designate a newer entry).
        // Entries of older queues have a sequence <= their entry id, so the new ones always sort after them.
        val created = store.create(QUEUE_SOUP, entry, false)
            ?: throw MobileSyncException("Failed to append entry to $QUEUE_SOUP")
        created.put(SEQUENCE, created.getLong(SmartStore.SOUP_ENTRY_ID))
        store.update(QUEUE_SOUP, created, created.getLong(SmartStore.SOUP_ENTRY_ID), false)
            ?: throw MobileSyncException("Failed to append entry to $QUEUE_SOUP")
    }

    /**
     * Runs [block] in one SmartStore transaction: everything it writes is committed, or nothing is.
     * Failures are reported as [MobileSyncException].
     */
    internal fun <T> inTransaction(store: SmartStore, soupName: String, block: () -> T): T {
        synchronized(store.database) {
            store.beginTransaction()
            try {
                val result = block()
                store.setTransactionSuccessful()
                return result
            } catch (e: MobileSyncException) {
                throw e
            } catch (e: JSONException) {
                throw MobileSyncException("Local write to $soupName failed", e)
            } catch (e: SmartStoreException) {
                throw MobileSyncException("Local write to $soupName failed", e)
            } catch (e: SQLException) {
                throw MobileSyncException("Local write to $soupName failed", e)
            } finally {
                store.endTransaction()
            }
        }
    }
}
