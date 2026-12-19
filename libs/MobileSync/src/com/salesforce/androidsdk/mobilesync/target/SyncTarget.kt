/*
 * Copyright (c) 2014-present, salesforce.com, inc.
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
package com.salesforce.androidsdk.mobilesync.target

import android.text.TextUtils
import android.text.TextUtils.join
import com.salesforce.androidsdk.mobilesync.manager.SyncManager
import com.salesforce.androidsdk.mobilesync.util.Constants
import com.salesforce.androidsdk.mobilesync.util.MobileSyncLogger
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.smartstore.store.QuerySpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import com.salesforce.androidsdk.util.JSONObjectHelper
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.lang.Long.valueOf
import java.util.SortedSet
import java.util.TreeSet

/**
 * Abstract super class for SyncUpTarget and SyncDownTarget
 *
 * Targets handle interactions with local store and with remote server.
 *
 * Default targets use SmartStore for local store and __local_*__ fields to flag dirty (i.e. locally created/updated/deleted) records.
 * Custom targets can use a different local store and/or different fields to flag dirty records.
 *
 * Default targets use SObject Rest API to read/write records to the server.
 * Custom targets can use different end points to read/write records to the server.
 */
abstract class SyncTarget @JvmOverloads constructor(
    idFieldName: String? = null,
    modificationDateFieldName: String? = null
) {
    /**
     * @return The field name of the ID field of the record.  Defaults to "Id".
     */
    val idFieldName: String

    /**
     * @return The field name of the modification date field of the record.  Defaults to "LastModifiedDate".
     */
    val modificationDateFieldName: String

    constructor(target: JSONObject?) : this(
        if (target != null) JSONObjectHelper.optString(target, ID_FIELD_NAME) else null,
        if (target != null) JSONObjectHelper.optString(
            target,
            MODIFICATION_DATE_FIELD_NAME
        ) else null
    )

    init {
        this.idFieldName = idFieldName ?: Constants.ID
        this.modificationDateFieldName = modificationDateFieldName
            ?: Constants.LAST_MODIFIED_DATE
    }

    /**
     * @return json representation of target
     * @throws JSONException
     */
    @Throws(JSONException::class)
    open fun asJSON(): JSONObject {
        return with(JSONObject()) {
            put(ANDROID_IMPL, this@SyncTarget.javaClass.name)
            put(ID_FIELD_NAME, idFieldName)
            put(MODIFICATION_DATE_FIELD_NAME, modificationDateFieldName)
        }
    }

    /**
     * Return ids of "dirty" records (records locally created/upated or deleted)
     * @param syncManager
     * @param soupName
     * @param idField
     * @return
     * @throws JSONException
     */
    @Throws(JSONException::class)
    fun getDirtyRecordIds(
        syncManager: SyncManager,
        soupName: String,
        idField: String
    ): SortedSet<String> {
        val dirtyRecordsSql = getDirtyRecordIdsSql(soupName, idField)
        return getIdsWithQuery(syncManager, dirtyRecordsSql)
    }

    /**
     * Return SmartSQL to identify dirty records
     * @param soupName
     * @param idField
     * @return
     */
    protected open fun getDirtyRecordIdsSql(soupName: String, idField: String): String {
        return String.format(
            "SELECT {%s:%s} FROM {%s} WHERE {%s:%s} IN ('true', 1) ORDER BY {%s:%s} ASC",
            soupName,
            idField,
            soupName,
            soupName,
            LOCAL,
            soupName,
            idField
        )
    }

    @Throws(JSONException::class)
    protected fun getIdsWithQuery(syncManager: SyncManager, idsSql: String): SortedSet<String> {
        val ids: SortedSet<String> = TreeSet()
        val smartQuerySpec = QuerySpec.buildSmartQuerySpec(idsSql, PAGE_SIZE)
        var hasMore = true
        var pageIndex = 0
        while (hasMore) {
            val results = syncManager.smartStore.query(smartQuerySpec, pageIndex)
            hasMore = results.length() == PAGE_SIZE
            ids.addAll(toSortedSet(results))
            pageIndex++
        }
        return ids
    }

    /**
     * Save cleaned record in local store
     * @param syncManager
     * @param soupName
     * @param record
     */
    @Throws(JSONException::class)
    fun cleanAndSaveInLocalStore(syncManager: SyncManager, soupName: String, record: JSONObject) {
        cleanAndSaveInSmartStore(syncManager.smartStore, soupName, record, idFieldName, true)
        MobileSyncLogger.d(TAG, "cleanAndSaveInLocalStore", record)
    }

    /**
     * Save record in local store
     * @param syncManager
     * @param soupName
     * @param record
     */
    @Throws(JSONException::class)
    protected fun saveInLocalStore(
        syncManager: SyncManager,
        soupName: String,
        record: JSONObject
    ) {
        saveInSmartStore(syncManager.smartStore, soupName, record, idFieldName, true)
        MobileSyncLogger.d(TAG, "saveInLocalStore", record)
    }

    @Throws(JSONException::class)
    fun cleanAndSaveInSmartStore(
        smartStore: SmartStore,
        soupName: String,
        record: JSONObject,
        idFieldName: String?,
        handleTx: Boolean
    ) {
        cleanRecord(record)
        saveInSmartStore(smartStore, soupName, record, idFieldName, handleTx)
    }

    @Throws(JSONException::class)
    protected fun saveInSmartStore(
        smartStore: SmartStore,
        soupName: String,
        record: JSONObject,
        idFieldName: String?,
        handleTx: Boolean
    ) {
        writeToSmartStore(smartStore, soupName, record, idFieldName, handleTx)
    }

    /** Called when a save of [record] is skipped because of a local change, so that a sync down does not move past it. No-op by default */
    internal open fun recordSkipped(record: JSONObject) {}

    /**
     * Cleans and saves a record of a sync down page inside the caller's transaction. Unlike
     * [cleanAndSaveInSmartStore], a write that SmartStore reports as not done (null result, no exception)
     * throws, so the transaction rolls back and the sync fails instead of committing with the old record
     * in place and its queued edits dropped.
     *
     * @return the queue key (`Id`) of the record the save replaced, whose queued edits the caller drops: queue entries
     * are keyed by `Id` whatever the id field of the target, so with another id field it is the `Id` of the row
     * that held the record before the save (null when there was none), not the value of the id field.
     */
    @Throws(JSONException::class)
    internal fun cleanAndSaveInSmartStoreStrict(
        smartStore: SmartStore,
        soupName: String,
        record: JSONObject,
        idFieldName: String?
    ): String? {
        // A soup entry id naming a row whose Id differs from the incoming one, while another row already holds the incoming
        // Id, cannot be honored (two rows would end up with the same Id and the queued edit could not replay): the save
        // targets the row that holds the Id, whatever the configured key of the target
        val holder = clashingHolderRow(smartStore, soupName, record, idFieldName)
        // Another row may hold the incoming custom key (the server moved a unique key from that record to this one): its key
        // is stale, and left in place it would make the lookup on the key find two rows. It is cleared; the record comes
        // back with its own key at its next sync down. A row with local changes is never touched: the record is not saved.
        // The row the save lands on is the holder, else the one the record carries the soup entry id of (also when its Id matches)
        val own = holder ?: if (record.has(SmartStore.SOUP_ENTRY_ID)) record.getLong(SmartStore.SOUP_ENTRY_ID) else null
        if (own != null && idFieldName != null && idFieldName != Constants.ID && smartStore.hasIndexForPath(soupName, idFieldName)) {
            SmartStore.project(record, idFieldName)?.let { key ->
                val other = try { smartStore.lookupSoupEntryId(soupName, idFieldName, key.toString()) } catch (e: SmartStore.SmartStoreException) { -1L }
                if (other != -1L && other != own) {
                    val stale = smartStore.retrieve(soupName, other).optJSONObject(0)
                    if (stale != null) {
                        if (isDirtyRow(smartStore, soupName, stale)) {
                            recordSkipped(record)
                            return null
                        }
                        removePath(stale, idFieldName)
                        smartStore.update(soupName, stale, other, false)
                    }
                }
            }
        }
        if (holder != null) record.put(SmartStore.SOUP_ENTRY_ID, holder)
        val queueId = queueIdBeforeSave(smartStore, soupName, record, idFieldName)
        // Read before the save: a local id used by rows of several soups (legacy data) cannot be attributed to one record
        val ambiguous = queueId != null && isLocalId(queueId) && SyncQueue.soupsUsingId(smartStore, null, queueId).size >= 2
        cleanRecord(record)
        writeToSmartStore(smartStore, soupName, record, idFieldName, false)
            ?: throw SmartStore.SmartStoreException("Failed to save record in soup $soupName")
        // The server record replaced a local one found by its custom key: what depends on the local record follows it
        val newId = record.optString(Constants.ID)
        if (!ambiguous && queueId != null && isLocalId(queueId) && newId.isNotEmpty() && newId != queueId) {
            SyncQueue.remapReferences(smartStore, soupName, queueId, newId)
        }
        return queueId
    }

    /**
     * The keys a save of [record] writes over: its own value of [idField] and the value of the row the save replaces,
     * found the way the save finds it (the soup entry id the record carries, else the same typed lookup as the upsert on
     * [idField]), so that a value written differently (`42.0` for a stored `42` in an integer index) is the same row.
     * Used to leave dirty rows alone.
     */
    @Throws(JSONException::class)
    internal fun savedKeys(smartStore: SmartStore, soupName: String, record: JSONObject, idField: String): List<String> {
        val keys = ArrayList<String>(2)
        SmartStore.project(record, idField)?.toString()?.let { keys.add(it) }
        val rowId = savedRowId(smartStore, soupName, record, idField)
        if (rowId != -1L) {
            smartStore.retrieve(soupName, rowId).optJSONObject(0)
                ?.let { SmartStore.project(it, idField)?.toString() }?.let { keys.add(it) }
        }
        return keys
    }

    /**
     * The soup entry id of the row a save of [record] replaces (-1 if none): the soup entry id the record carries, else the
     * row the typed lookup of the upsert on [idField] finds. The identity of the row, not a key string: a dirty row is
     * recognized by it even when the key of its JSON and the one of its index differ (`42.5` in an integer index is `42`).
     */
    @Throws(JSONException::class)
    internal fun savedRowId(smartStore: SmartStore, soupName: String, record: JSONObject, idField: String): Long {
        clashingHolderRow(smartStore, soupName, record, idField)?.let { return it }
        if (record.has(SmartStore.SOUP_ENTRY_ID)) return record.getLong(SmartStore.SOUP_ENTRY_ID)
        val incoming = SmartStore.project(record, idField) ?: return -1L
        if (!smartStore.hasSoup(soupName) || !smartStore.hasIndexForPath(soupName, idField)) return -1L
        return try {
            smartStore.lookupSoupEntryId(soupName, idField, incoming.toString() + "")
        } catch (e: SmartStore.SmartStoreException) {
            -1L
        }
    }

    /**
     * The soup entry id of the row that already holds the incoming `Id` of [record], when the save would not go to it
     * (honoring it would leave two rows with the same `Id`); null otherwise. The save would not go to it when the record
     * carries the soup entry id of another row (whose `Id` differs from the incoming one), or, without one, when the
     * lookup on the configured key ([idField], other than `Id`) finds another row or none (a new key for a known `Id`).
     */
    @Throws(JSONException::class)
    private fun clashingHolderRow(smartStore: SmartStore, soupName: String, record: JSONObject, idField: String?): Long? {
        val incomingId = record.optString(Constants.ID).takeIf { it.isNotEmpty() } ?: return null
        if (!smartStore.hasSoup(soupName) || !smartStore.hasIndexForPath(soupName, Constants.ID)) return null
        val target: Long
        if (record.has(SmartStore.SOUP_ENTRY_ID)) {
            target = record.getLong(SmartStore.SOUP_ENTRY_ID)
            // A row that does not exist is a failed write (reported by the save), not a clash
            val carriedRow = smartStore.retrieve(soupName, target).optJSONObject(0) ?: return null
            val carriedIdValue = carriedRow.optString(Constants.ID)
            if (carriedIdValue == incomingId || otherIdForm(incomingId) == carriedIdValue) return null
        } else {
            val key = if (idField == null || idField == Constants.ID) null else SmartStore.project(record, idField)
            target = if (key == null || !smartStore.hasIndexForPath(soupName, idField)) -1L else try {
                smartStore.lookupSoupEntryId(soupName, idField, key.toString())
            } catch (e: SmartStore.SmartStoreException) {
                -1L
            }
        }
        val holder = try {
            smartStore.lookupSoupEntryId(soupName, Constants.ID, incomingId)
        } catch (e: SmartStore.SmartStoreException) {
            -1L
        }
        // Keyed by Id, the save lands on the exact holder itself: nothing to redirect
        if (holder != -1L) return if (!record.has(SmartStore.SOUP_ENTRY_ID) && (idField == null || idField == Constants.ID)) null else holder.takeIf { it != target }
        // No row has this exact Id: a row may hold the same record under the other form of the Salesforce id (15 / 18 characters)
        val other = otherIdForm(incomingId) ?: return null
        val equivalent = try {
            smartStore.lookupSoupEntryId(soupName, Constants.ID, other)
        } catch (e: SmartStore.SmartStoreException) {
            -1L
        }
        return equivalent.takeIf { it != -1L && it != target }
    }

    /** True if the row has local changes: a dirty flag set (boolean, `"true"` or 1), or a queued entry for its `Id` in [soupName] */
    private fun isDirtyRow(smartStore: SmartStore, soupName: String, row: JSONObject): Boolean {
        fun set(v: Any?) = v == true || v == "true" || (v is Number && v.toInt() == 1)
        if (listOf(LOCAL, LOCALLY_CREATED, LOCALLY_UPDATED, LOCALLY_DELETED).any { set(row.opt(it)) }) return true
        val id = row.optString(Constants.ID)
        if (id.isEmpty()) return false
        val forms = listOfNotNull(id, otherIdForm(id))
        return SyncQueue.queuedRecordIds(smartStore, soupName).any { it in forms }
    }

    /** Removes the value at [path] (dotted, like SmartStore's index paths) from [obj] */
    private fun removePath(obj: JSONObject, path: String) {
        var current: JSONObject = obj
        val parts = path.split('.')
        for (part in parts.dropLast(1)) current = current.optJSONObject(part) ?: return
        current.remove(parts.last())
    }

    /** The other form (15 / 18 characters) of a Salesforce id, null for anything else */
    private fun otherIdForm(id: String): String? = when {
        isLocalId(id) -> null
        id.length == 18 -> id.substring(0, 15)
        id.length == 15 && id.all { it.code < 128 && it.isLetterOrDigit() } ->
            id + (0 until 3).map { chunk ->
                val bits = (0 until 5).sumOf { i -> if (id[chunk * 5 + i] in 'A'..'Z') 1 shl i else 0 }
                "ABCDEFGHIJKLMNOPQRSTUVWXYZ012345"[bits]
            }.joinToString("")
        else -> null
    }

    /** Soup entry ids of the dirty rows of [soupName], as [getDirtyRecordIdsSql] of this target defines them */
    @Throws(JSONException::class)
    internal fun dirtyRowIds(syncManager: SyncManager, soupName: String): Set<String> {
        val rows = TreeSet(getDirtyRecordIds(syncManager, soupName, SmartStore.SOUP_ENTRY_ID))
        // A row with a queued edit is dirty whatever its dirty flag reads in the index (a boolean in an integer index
        // projects NULL): the queue is asked, by exact soup and record id
        val smartStore = syncManager.smartStore
        if (smartStore.hasSoup(soupName) && smartStore.hasIndexForPath(soupName, Constants.ID)) {
            for (queued in SyncQueue.queuedRecordIds(smartStore, soupName)) {
                for (form in listOfNotNull(queued, otherIdForm(queued))) {
                    val row = try { smartStore.lookupSoupEntryId(soupName, Constants.ID, form) } catch (e: SmartStore.SmartStoreException) { -1L }
                    if (row != -1L) rows.add(row.toString())
                }
            }
        }
        return rows
    }

    @Throws(JSONException::class)
    private fun queueIdBeforeSave(smartStore: SmartStore, soupName: String, record: JSONObject, idFieldName: String?): String? {
        // A record that carries the soup entry id replaces that row: the queue key is the id the row has now
        // (the incoming Id may differ, e.g. the server id replacing a local one)
        if (record.has(SmartStore.SOUP_ENTRY_ID)) {
            // A row without an Id (a placeholder) has no queued edit; the incoming Id belongs to another row, if any
            return smartStore.retrieve(soupName, record.getLong(SmartStore.SOUP_ENTRY_ID)).optJSONObject(0)
                ?.optString(Constants.ID)?.takeIf { it.isNotEmpty() }
        }
        if (idFieldName == null || idFieldName == Constants.ID) return record.optString(Constants.ID).takeIf { it.isNotEmpty() }
        val soupEntryId = if (record.has(SmartStore.SOUP_ENTRY_ID)) record.getLong(SmartStore.SOUP_ENTRY_ID)
        // The value is found along the (dotted) path like SmartStore's upsert does
        else SmartStore.project(record, idFieldName)?.toString()
            ?.let { smartStore.lookupSoupEntryId(soupName, idFieldName, it) } ?: -1L
        if (soupEntryId == -1L) return null
        return smartStore.retrieve(soupName, soupEntryId).optJSONObject(0)?.optString(Constants.ID)?.takeIf { it.isNotEmpty() }
    }

    @Throws(JSONException::class)
    private fun writeToSmartStore(
        smartStore: SmartStore,
        soupName: String,
        record: JSONObject,
        idFieldName: String?,
        handleTx: Boolean
    ): JSONObject? {
        return if (record.has(SmartStore.SOUP_ENTRY_ID)) {
            // Record came from smartstore
            smartStore.update(soupName, record, record.getLong(SmartStore.SOUP_ENTRY_ID), handleTx)
        } else {
            // Record came from server
            smartStore.upsert(soupName, record, idFieldName, handleTx)
        }
    }

    @Throws(JSONException::class)
    fun cleanRecord(record: JSONObject) {
        record.put(LOCAL, false)
        record.put(LOCALLY_CREATED, false)
        record.put(LOCALLY_UPDATED, false)
        record.put(LOCALLY_DELETED, false)
        record.put(LAST_ERROR, null)
    }

    /**
     * Save records to local store
     * @param syncManager
     * @param soupName
     * @param records
     * @param syncId
     * @throws JSONException
     */
    @Throws(JSONException::class)
    open fun saveRecordsToLocalStore(
        syncManager: SyncManager,
        soupName: String,
        records: JSONArray,
        syncId: Long
    ) {
        val smartStore = syncManager.smartStore
        synchronized(smartStore.database) {
            try {
                smartStore.beginTransaction()
                val savedIds = mutableListOf<String>()
                for (i in 0 until records.length()) {
                    val record = JSONObject(records.getJSONObject(i).toString())
                    addSyncId(record, syncId)
                    cleanAndSaveInSmartStoreStrict(smartStore, soupName, record, idFieldName)?.let { savedIds.add(it) }
                }
                // The server version wins over the queued edits of the records just saved
                if (dropsQueueEntriesOnSave) SyncQueue.dropEntries(smartStore, soupName, savedIds)
                smartStore.setTransactionSuccessful()
            } finally {
                smartStore.endTransaction()
            }
        }
    }

    /**
     * True if the records saved by a sync down with this target replace the queued edits of the same
     * records (see [SyncQueue.dropEntries]). False for the targets that do not save records into app soups.
     */
    internal open val dropsQueueEntriesOnSave: Boolean
        get() = true

    @Throws(JSONException::class)
    fun addSyncId(record: JSONObject, syncId: Long) {
        if (syncId >= 0) {
            record.put(SYNC_ID, syncId)
        }
    }

    /**
     * Delete the records with the given ids
     * @param syncManager
     * @param soupName
     * @param ids
     * @param idField
     */
    protected fun deleteRecordsFromLocalStore(
        syncManager: SyncManager,
        soupName: String,
        ids: Set<String>,
        idField: String?
    ) {
        if (ids.isNotEmpty()) {
            val escapedIds = ids.map { it.replace("'", "''") }
            val smartSql =
                "SELECT {$soupName:${SmartStore.SOUP_ENTRY_ID}} FROM {$soupName} WHERE {$soupName:$idField} IN ('${
                    join(/* delimiter = */ "', '", /* tokens = */ escapedIds)
                }')"
            val querySpec = QuerySpec.buildSmartQuerySpec(smartSql, Int.MAX_VALUE)
            syncManager.smartStore.deleteByQuery(soupName, querySpec)
        }
    }

    @Throws(JSONException::class)
    private fun toSortedSet(jsonArray: JSONArray): SortedSet<String> {
        val set: SortedSet<String> = TreeSet()
        for (i in 0 until jsonArray.length()) {
            // A dirty row may have no value for the key (a record created offline, optional custom key)
            val row = jsonArray.getJSONArray(i)
            if (!row.isNull(0)) set.add(row.getString(0))
        }
        return set
    }

    /**
     * Given a record, return true if it was locally created
     * @param record
     * @return
     */
    fun isLocallyCreated(record: JSONObject): Boolean {
        return record.optBoolean(LOCALLY_CREATED)
    }

    /**
     * Given a record, return true if it was locally updated
     * @param record
     * @return
     */
    fun isLocallyUpdated(record: JSONObject): Boolean {
        return record.optBoolean(LOCALLY_UPDATED)
    }

    /**
     * Given a record, return true if it was locally deleted
     * @param record
     * @return
     */
    fun isLocallyDeleted(record: JSONObject): Boolean {
        return record.optBoolean(LOCALLY_DELETED)
    }

    /**
     * Given a record, return true if it was locally created/updated or deleted
     * @param record
     * @return
     * @throws JSONException
     */
    @Throws(JSONException::class)
    fun isDirty(record: JSONObject): Boolean {
        return record.getBoolean(LOCAL)
    }

    /**
     * Get record from local store by storeId
     * @param syncManager
     * @param storeId
     * @throws  JSONException
     */
    @Throws(JSONException::class)
    fun getFromLocalStore(
        syncManager: SyncManager,
        soupName: String,
        storeId: String
    ): JSONObject {
        return syncManager.smartStore.retrieve(soupName, valueOf(storeId))
            .getJSONObject(0)
    }

    /**
     * Get records from local store by storeId
     * @param syncManager
     * @param storeIds
     * @throws  JSONException
     */
    @Throws(JSONException::class)
    fun getFromLocalStore(
        syncManager: SyncManager,
        soupName: String,
        storeIds: List<String>
    ): List<JSONObject> {
        val storeIdsLong = arrayOfNulls<Long>(storeIds.size)
        for (i in storeIds.indices) {
            storeIdsLong[i] = valueOf(storeIds[i])
        }
        return JSONObjectHelper.toList(syncManager.smartStore.retrieve(soupName, *storeIdsLong))
    }

    /**
     * Delete record from local store
     * @param syncManager
     * @param soupName
     * @param record
     */
    @Throws(JSONException::class)
    fun deleteFromLocalStore(syncManager: SyncManager, soupName: String, record: JSONObject) {
        MobileSyncLogger.d(TAG, "deleteFromLocalStore", record)
        syncManager.smartStore.delete(soupName, record.getLong(SmartStore.SOUP_ENTRY_ID))
    }

    companion object {
        // Sync targets expect the following fields in locally stored records
        const val LOCALLY_CREATED = "__locally_created__"
        const val LOCALLY_UPDATED = "__locally_updated__"
        const val LOCALLY_DELETED = "__locally_deleted__"
        const val LOCAL = "__local__"
        const val LOCAL_ID_PREFIX = "local_"

        // Field added to record to capture last sync error if any
        const val LAST_ERROR = "__last_error__"

        // Field added to record to remember sync it came through
        const val SYNC_ID = "__sync_id__"
        private const val TAG = "SyncTarget"

        // Page size used when reading from smartstore
        private const val PAGE_SIZE = 2000
        const val ANDROID_IMPL = "androidImpl"
        const val ID_FIELD_NAME = "idFieldName"
        const val MODIFICATION_DATE_FIELD_NAME = "modificationDateFieldName"

        /**
         * Generate local id for record
         * @return generated id
         */
        @JvmStatic
        fun createLocalId(): String {
            return LOCAL_ID_PREFIX + System.nanoTime()
        }

        /**
         * Return true if id was generated locally
         * @param id
         * @return true if generated locally
         */
        fun isLocalId(id: String): Boolean {
            return id.startsWith(LOCAL_ID_PREFIX)
        }
    }
}