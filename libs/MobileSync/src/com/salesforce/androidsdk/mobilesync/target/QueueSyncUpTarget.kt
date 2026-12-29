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
package com.salesforce.androidsdk.mobilesync.target

import com.salesforce.androidsdk.mobilesync.manager.SyncManager
import com.salesforce.androidsdk.mobilesync.util.Constants
import com.salesforce.androidsdk.mobilesync.util.MobileSyncLogger
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.rest.RestRequest
import com.salesforce.androidsdk.rest.RestResponse
import com.salesforce.androidsdk.util.JSONObjectHelper
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URLEncoder

/**
 * Sync up target that replays the entries of the sync-up change queue
 * ([SyncQueue.QUEUE_SOUP]) in `sequence` order, instead of looking at the dirty flags of the records. Consecutive
 * entries that do not depend on each other are sent in one Composite request (see [maxBatchSize]).
 *
 * Use it with a sync up whose soup name is [SyncQueue.QUEUE_SOUP]; the soup of each record comes
 * from the entry itself. The requests are built from the entries:
 * - CREATE: `POST /sobjects/<type>` (or an upsert when [externalIdFieldName] is set and the record
 *   has a value for it) with the `changes` of the entry
 * - UPDATE: `PATCH /sobjects/<type>/<id>` with the `changes` of the entry
 * - DELETE: `DELETE /sobjects/<type>/<id>`
 *
 * The `createFieldlist` and `updateFieldlist` options are ignored. `fieldlist` is read only by the
 * 404-on-update recovery. With merge mode `LEAVE_IF_CHANGED`, an UPDATE or DELETE entry of a server record is first
 * compared with the server record (see [checkConflict]); a conflict parks the entry. The replay itself is done by
 * [com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTask].
 *
 * Error policy: transport errors (no response, 5xx, 401, 408, 429, `REQUEST_LIMIT_EXCEEDED`) fail the
 * sync and the entry stays at the head of the queue. A permanent (record-level) error, HTTP 4xx or a
 * local problem with the entry, is handled as per [onPermanentError]: [PermanentErrorPolicy.PARK]
 * (default) parks the entry and its dependants and goes on, [PermanentErrorPolicy.STOP] fails the sync
 * at that entry. When [maxAttempts] is positive, an entry whose `attempts` reaches it is parked.
 */
open class QueueSyncUpTarget : SyncUpTarget {

    /** What to do when the server rejects an entry for its record (permanent error) */
    enum class PermanentErrorPolicy {
        /** Park the entry and its dependants (status `PARKED`), and replay the rest of the queue */
        PARK,

        /** Fail the sync at that entry, which stays `PENDING` at the head of the queue */
        STOP
    }

    /** What to do with an entry rejected for its record (default [PermanentErrorPolicy.PARK]) */
    val onPermanentError: PermanentErrorPolicy

    /** An entry whose `attempts` reaches this value is parked; 0 (default) means never */
    val maxAttempts: Int

    /**
     * Most entries sent in one Composite request (default 25, the Composite limit; clamped to `1...25`). Consecutive
     * entries that do not depend on each other are sent together; 1 turns batching off. Batched entries are built by this
     * class: a subclass that overrides `createOnServer`, `updateOnServer` or `deleteOnServer` must set it to 1.
     */
    val maxBatchSize: Int

    /**
     * Constructs a QueueSyncUpTarget.
     *
     * @param externalIdFieldName Name of the external id field used to upsert created records, or null to always create
     * @param idFieldName Name of the id field of the records (defaults to `Id`)
     * @param modificationDateFieldName Name of the modification date field of the records
     * @param onPermanentError What to do with an entry rejected for its record
     * @param maxAttempts Attempts after which an entry is parked, 0 for never
     * @param maxBatchSize Most entries sent in one Composite request, clamped to `1...25` (1 turns batching off)
     * @throws IllegalArgumentException if [maxAttempts] is negative
     */
    @JvmOverloads
    constructor(
        externalIdFieldName: String? = null,
        idFieldName: String? = null,
        modificationDateFieldName: String? = null,
        onPermanentError: PermanentErrorPolicy = PermanentErrorPolicy.PARK,
        maxAttempts: Int = 0,
        maxBatchSize: Int = defaultMaxBatchSize
    ) : super(null, null, idFieldName, modificationDateFieldName, externalIdFieldName) {
        require(maxAttempts >= 0) { "maxAttempts cannot be negative: $maxAttempts" }
        this.onPermanentError = onPermanentError
        this.maxAttempts = maxAttempts
        this.maxBatchSize = maxBatchSize.coerceIn(1, MAX_BATCH_SIZE)
        requireIdField()
    }

    /**
     * Constructs a QueueSyncUpTarget from its JSON representation (used by [SyncUpTarget.fromJSON]).
     *
     * @param target The target as JSON
     * @throws JSONException
     */
    @Throws(JSONException::class)
    constructor(target: JSONObject) : super(target) {
        // The inherited field lists would restrict the fields sent by the base class: never keep them
        createFieldlist = null
        updateFieldlist = null
        // Persisted values that are not valid are clamped to the defaults: a sync must stay loadable
        onPermanentError = when (val policy = target.opt(ON_PERMANENT_ERROR)) {
            null, JSONObject.NULL -> PermanentErrorPolicy.PARK
            else -> PermanentErrorPolicy.entries.firstOrNull { it.name == policy } ?: run {
                MobileSyncLogger.w(TAG, "Invalid $ON_PERMANENT_ERROR in persisted target ($policy), using ${PermanentErrorPolicy.PARK}")
                PermanentErrorPolicy.PARK
            }
        }
        maxAttempts = when (val max = target.opt(MAX_ATTEMPTS)) {
            null, JSONObject.NULL -> 0
            is Number -> {
                val asLong = max.toLong()
                if (max.toDouble() == asLong.toDouble() && asLong in 0..Int.MAX_VALUE) {
                    asLong.toInt()
                } else {
                    MobileSyncLogger.w(TAG, "Invalid $MAX_ATTEMPTS in persisted target ($max), using 0")
                    0
                }
            }
            else -> {
                MobileSyncLogger.w(TAG, "Invalid $MAX_ATTEMPTS in persisted target ($max), using 0")
                0
            }
        }
        maxBatchSize = when (val max = target.opt(MAX_BATCH_SIZE_KEY)) {
            null, JSONObject.NULL -> defaultMaxBatchSize
            is Number -> max.toDouble().let {
                if (it.isNaN() || it != Math.floor(it)) {
                    MobileSyncLogger.w(TAG, "Invalid $MAX_BATCH_SIZE_KEY in persisted target ($max), using $defaultMaxBatchSize")
                    defaultMaxBatchSize
                } else {
                    it.coerceIn(1.0, MAX_BATCH_SIZE.toDouble()).toInt()
                }
            }
            else -> {
                MobileSyncLogger.w(TAG, "Invalid $MAX_BATCH_SIZE_KEY in persisted target ($max), using $defaultMaxBatchSize")
                defaultMaxBatchSize
            }
        }
        requireIdField()
    }

    /** The queue write API stores and looks up records under `Id`: replay must use the same field */
    private fun requireIdField() {
        require(idFieldName == Constants.ID) { "QueueSyncUpTarget only supports ${Constants.ID} as id field (was $idFieldName)" }
    }

    /** @return json representation of target, without the inherited (ignored) field lists */
    @Throws(JSONException::class)
    override fun asJSON(): JSONObject = super.asJSON().apply {
        remove(CREATE_FIELDLIST)
        remove(UPDATE_FIELDLIST)
        put(ON_PERMANENT_ERROR, onPermanentError.name)
        put(MAX_ATTEMPTS, maxAttempts)
        put(MAX_BATCH_SIZE_KEY, maxBatchSize)
    }

    /** Outcome of the replay of one queue entry */
    internal enum class Outcome {
        /** The server accepted the request */
        SUCCESS,

        /** The server rejected the request for that record (HTTP 4xx): the sync goes on */
        RECORD_ERROR,

        /** The request could not be done or the server is unavailable (5xx, limits): the sync fails */
        TRANSPORT_ERROR
    }

    /**
     * Result of the replay of one entry.
     *
     * @property outcome What happened
     * @property serverId For a successful CREATE, the id given by the server
     * @property error For a failure, the error body returned by the server
     * @property serverChanged True if the server accepted a write (2xx); false for a DELETE answered 404 or a failure
     * @property httpStatus HTTP status of a failed request, 0 if not known
     * @property errorCode `errorCode` of the first error of the answer of a failed request, if any
     * @property accepted True for a failure that happened after the server accepted an upsert (its record could not be identified)
     */
    internal class ReplayResult(
        val outcome: Outcome,
        val serverId: String? = null,
        val error: String? = null,
        val serverChanged: Boolean = outcome == Outcome.SUCCESS,
        val httpStatus: Int = 0,
        val errorCode: String? = null,
        val accepted: Boolean = false
    ) {
        /** True if the server says the record does not exist (anymore): 404 with `NOT_FOUND` or `ENTITY_IS_DELETED` */
        val isRecordGone: Boolean
            get() = httpStatus == HttpURLConnection.HTTP_NOT_FOUND && (errorCode == NOT_FOUND || errorCode == ENTITY_IS_DELETED)
    }

    /**
     * Sends the request for one queue entry.
     *
     * @param syncManager The sync manager
     * @param kind Kind of the entry
     * @param sobjectType Type of the record
     * @param recordId Id of the record (a server id, except for a CREATE)
     * @param changes Fields to send (null for a DELETE)
     * @param plainCreate For a CREATE: the external id value was a local id when written, so it is a plain create even though remapping made the value look like a server id
     * @return The outcome; IOException (no response) propagates
     */
    @Throws(JSONException::class, IOException::class)
    internal fun replay(
        syncManager: SyncManager,
        kind: SyncQueue.Kind,
        sobjectType: String,
        recordId: String,
        changes: JSONObject?,
        plainCreate: Boolean = false
    ): ReplayResult {
        lastError = null
        val fields = changes?.let {
            buildFieldsMap(it, it.keys().asSequence().toList(), idFieldName, modificationDateFieldName)
        } ?: HashMap()
        return when (kind) {
            SyncQueue.Kind.CREATE -> create(syncManager, sobjectType, changes, fields, plainCreate)
            SyncQueue.Kind.UPDATE -> {
                val status = updateOnServer(syncManager, sobjectType, recordId, fields)
                result(status)
            }
            SyncQueue.Kind.DELETE -> {
                // A record that is already gone is a success
                val status = deleteOnServer(syncManager, sobjectType, recordId)
                if (status == HttpURLConnection.HTTP_NOT_FOUND) ReplayResult(Outcome.SUCCESS, serverChanged = false) else result(status)
            }
        }
    }

    /**
     * The request of a batched entry (not an upsert): the one [replay] sends, built by the same code.
     * Not built through the `...OnServer` methods of the base class: a subclass that overrides them must use a [maxBatchSize] of 1.
     */
    @Throws(JSONException::class)
    internal fun batchRequest(
        syncManager: SyncManager,
        kind: SyncQueue.Kind,
        sobjectType: String,
        recordId: String,
        changes: JSONObject?,
        plainCreate: Boolean
    ): RestRequest {
        val fields = changes?.let {
            buildFieldsMap(it, it.keys().asSequence().toList(), idFieldName, modificationDateFieldName)
        } ?: HashMap()
        return when (kind) {
            SyncQueue.Kind.CREATE -> createRequest(syncManager, sobjectType, changes, fields, plainCreate).first
            SyncQueue.Kind.UPDATE -> RestRequest.getRequestForUpdate(syncManager.apiVersion, sobjectType, recordId, fields)
            SyncQueue.Kind.DELETE -> RestRequest.getRequestForDelete(syncManager.apiVersion, sobjectType, recordId)
        }
    }

    /**
     * The result of a sub-response of a batch, classified like the answer of the same request sent alone: a 404 on a
     * DELETE is a success, the id of a CREATE comes from the body like the body of a `201`.
     */
    internal fun batchResult(kind: SyncQueue.Kind, statusCode: Int, body: String?): ReplayResult {
        if (!RestResponse.isSuccess(statusCode)) {
            return if (kind == SyncQueue.Kind.DELETE && statusCode == HttpURLConnection.HTTP_NOT_FOUND) {
                ReplayResult(Outcome.SUCCESS, serverChanged = false)
            } else {
                classify(statusCode, body)
            }
        }
        if (kind != SyncQueue.Kind.CREATE) return ReplayResult(Outcome.SUCCESS)
        // The server accepted the create (2xx): whatever goes wrong reading the answer, the record may exist there
        return try {
            serverIdResult(JSONObject(body ?: "").opt(Constants.LID), "creating").let {
                if (it.outcome == Outcome.SUCCESS) it else ReplayResult(it.outcome, error = it.error, accepted = true)
            }
        } catch (e: JSONException) {
            ReplayResult(Outcome.TRANSPORT_ERROR, error = "Create accepted but the answer is unusable: ${e.message}", accepted = true)
        }
    }

    /** The request that reads the modification date of a record (the retrieve of [checkConflict]) */
    internal fun conflictLookupRequest(syncManager: SyncManager, sobjectType: String, recordId: String): RestRequest =
        RestRequest.getRequestForRetrieve(syncManager.apiVersion, sobjectType, recordId, listOf(modificationDateFieldName))

    /**
     * Re-creates a record the server no longer has (404 on UPDATE under `OVERWRITE`): a plain
     * `POST /sobjects/<type>` with [body]. The external id field stays in the body (this is not the CREATE
     * path of an entry, which strips it for an upsert).
     *
     * @return The outcome, with the new id for a success; IOException (no response) propagates
     */
    @Throws(JSONException::class, IOException::class)
    internal fun recreate(syncManager: SyncManager, sobjectType: String, body: Map<String, Any>): ReplayResult {
        lastError = null
        val response = syncManager.sendSyncWithMobileSyncUserAgent(RestRequest.getRequestForCreate(syncManager.apiVersion, sobjectType, body))
        if (!response.isSuccess) {
            lastError = response.asString()
            return result(response.statusCode)
        }
        return serverIdResult(response.asJSONObject().opt(Constants.LID), "re-creating")
    }

    /**
     * The external id value of a CREATE that is an upsert, null for a plain create. The single validator
     * for request selection, body, 204 lookup, destination lookup, lookup cache and same-value deferral.
     * - nonblank string that is not a local id: the key
     * - number (not boolean): the key in its canonical string form (integers as plain digits, others in
     *   the shortest round-trip decimal form, no exponent), if it can be preserved (see [canonicalNumber])
     * - absent, JSON null, blank, local id: no key (plain create)
     * - boolean, object, array, or a number that cannot be preserved: no key too, but [unsupportedExternalIdType] rejects the entry
     * An upsert can land on any existing record of its type.
     */
    internal fun upsertExternalId(changes: JSONObject?): String? {
        if (externalIdFieldName == null || changes == null) return null
        return when (val raw = changes.opt(externalIdFieldName)) {
            is String -> raw.takeIf { it.isNotBlank() && !isLocalId(it) }
            is Number -> canonicalNumber(raw)
            else -> null
        }
    }

    /**
     * True if the CREATE must be a plain POST: flagged when its external id held a local id that was replaced, by the
     * id of the record created (sync up), or by the server id of a record a sync down saved in place of the local one
     */
    internal fun isPlainCreate(entry: JSONObject): Boolean {
        if (entry.optBoolean(SyncQueue.PLAIN_CREATE)) return true
        val fields = entry.optJSONArray(SyncQueue.LOCAL_ID_FIELDS) ?: return false
        return externalIdFieldName != null && (0 until fields.length()).any { fields.optString(it) == externalIdFieldName }
    }

    /** [upsertExternalId] of a queue entry: no key if its external id value was flagged as imprecise when written */
    internal fun entryUpsertExternalId(entry: JSONObject): String? =
        if (isImprecise(entry) || isPlainCreate(entry)) null else upsertExternalId(entry.optJSONObject(SyncQueue.CHANGES))

    /** [unsupportedExternalIdType] of a queue entry, including a value flagged as imprecise when written */
    internal fun entryUnsupportedExternalIdType(entry: JSONObject): String? =
        if (isImprecise(entry)) {
            "External id $externalIdFieldName is a number whose precision cannot be preserved; store it as a string"
        } else unsupportedExternalIdType(entry.optJSONObject(SyncQueue.CHANGES))

    /**
     * Message if the entry is an UPDATE that changes the external id field with a value flagged as imprecise
     * when written (it would be sent rounded in the body), else null
     */
    internal fun entryImpreciseUpdateProblem(entry: JSONObject): String? =
        if (entry.optString(SyncQueue.KIND) == SyncQueue.Kind.UPDATE.name && isImprecise(entry)) {
            "External id $externalIdFieldName is a number whose precision cannot be preserved; store it as a string"
        } else null

    private fun isImprecise(entry: JSONObject): Boolean {
        val flagged = entry.optJSONArray(SyncQueue.IMPRECISE_FIELDS) ?: return false
        return externalIdFieldName != null && (0 until flagged.length()).any { flagged.optString(it) == externalIdFieldName }
    }

    /** Message if the external id value of [changes] has an unsupported type (boolean, object, array...), else null */
    internal fun unsupportedExternalIdType(changes: JSONObject?): String? {
        if (externalIdFieldName == null || changes == null) return null
        return when (val raw = changes.opt(externalIdFieldName)) {
            null, JSONObject.NULL, is String -> null
            is Number -> if (canonicalNumber(raw) == null) {
                "External id $externalIdFieldName is a number whose precision cannot be preserved; store it as a string"
            } else null
            else -> "Entry has an unsupported external id value type for $externalIdFieldName: ${raw.javaClass.simpleName}"
        }
    }

    /**
     * Canonical string of a number external id, or null if it cannot be preserved exactly (persistence in
     * SmartStore reads decimals back as doubles): integers that fit a Long give plain digits; floating
     * values (and decimals that are not integral) are accepted only if their shortest round-trip decimal
     * form has at most [MAX_FLOATING_DIGITS] significant digits, written without exponent.
     */
    private fun canonicalNumber(number: Number): String? {
        val decimal: java.math.BigDecimal = when (number) {
            is Int, is Long, is Short, is Byte -> return number.toLong().toString()
            is java.math.BigInteger -> return if (number.bitLength() <= 63) number.toString() else null
            is java.math.BigDecimal -> {
                val stripped = number.stripTrailingZeros()
                if (stripped.scale() <= 0) {
                    return if (stripped.toBigInteger().bitLength() <= 63) stripped.toBigInteger().toString() else null
                }
                // Not integral: must be exactly what its double form says
                val d = number.toDouble()
                if (d.isNaN() || d.isInfinite() || java.math.BigDecimal(d.toString()).compareTo(number) != 0) return null
                number
            }
            is Float -> if (number.isNaN() || number.isInfinite()) return null else java.math.BigDecimal(number.toString())
            else -> {
                val d = number.toDouble()
                if (d.isNaN() || d.isInfinite()) return null
                java.math.BigDecimal(d.toString()) // shortest round-trip form of the double
            }
        }
        val stripped = decimal.stripTrailingZeros()
        if (stripped.precision() > MAX_FLOATING_DIGITS) return null
        return (if (stripped.scale() <= 0) stripped.setScale(0) else stripped).toPlainString()
    }

    /** The request of a CREATE (an upsert when it has a key) and its external id key, null for a plain POST */
    private fun createRequest(
        syncManager: SyncManager,
        sobjectType: String,
        changes: JSONObject?,
        fields: Map<String, Any>,
        plainCreate: Boolean
    ): Pair<RestRequest, String?> {
        // Same decision as createOnServer(syncManager, record, fieldlist): the check on local ids is
        // there for an external id field that is the id field and holds a local id
        val externalId = if (plainCreate) null else upsertExternalId(changes)
        val request = if (externalId != null) {
            // The server rejects an upsert whose body repeats the external id field (INVALID_FIELD):
            // the value travels in the path only. The queued changes and the record keep the field.
            val body = fields.filterKeys { it != externalIdFieldName }
            RestRequest.getRequestForUpsert(syncManager.apiVersion, sobjectType, externalIdFieldName, encodePathSegment(externalId), body)
        } else {
            // No upsert key: the external id field (null, blank, non-string...) is left out of the plain POST too
            RestRequest.getRequestForCreate(syncManager.apiVersion, sobjectType, fields.filterKeys { it != externalIdFieldName })
        }
        return request to externalId
    }

    private fun create(
        syncManager: SyncManager,
        sobjectType: String,
        changes: JSONObject?,
        fields: Map<String, Any>,
        plainCreate: Boolean
    ): ReplayResult {
        val (request, externalId) = createRequest(syncManager, sobjectType, changes, fields, plainCreate)
        val response = syncManager.sendSyncWithMobileSyncUserAgent(request)
        if (!response.isSuccess) {
            lastError = response.asString()
            return result(response.statusCode)
        }
        if (response.statusCode == HttpURLConnection.HTTP_NO_CONTENT && externalId != null) {
            // An upsert that updated an existing record has no body: look the server id up
            return lookupServerId(syncManager, sobjectType, externalId)
        }
        // The server accepted the create (2xx): whatever goes wrong reading the answer, the record may exist there
        return try {
            serverIdResult(response.asJSONObject().opt(Constants.LID), "creating").let {
                if (it.outcome == Outcome.SUCCESS) it else ReplayResult(it.outcome, error = it.error, accepted = true)
            }
        } catch (e: IOException) {
            ReplayResult(Outcome.TRANSPORT_ERROR, error = "Create accepted but the answer is unreadable: ${e.message}", accepted = true)
        } catch (e: JSONException) {
            ReplayResult(Outcome.TRANSPORT_ERROR, error = "Create accepted but the answer is unusable: ${e.message}", accepted = true)
        }
    }

    /** Gets the id of the record with the given external id (`GET /sobjects/<type>/<field>/<value>?fields=Id`) */
    private fun lookupServerId(syncManager: SyncManager, sobjectType: String, externalId: String): ReplayResult {
        val request = lookupRequest(syncManager, sobjectType, externalId)
        // The upsert was accepted (204): whatever goes wrong from here on (send, status, body read or decode,
        // missing id), the write is not rejected, so the failure keeps `accepted`
        return try {
            val response = syncManager.sendSyncWithMobileSyncUserAgent(request)
            if (!response.isSuccess) {
                // Stopping the sync keeps the entry (and later ones, a DELETE for instance) for a retry.
                lastError = response.asString()
                ReplayResult(
                    Outcome.TRANSPORT_ERROR,
                    error = "Upsert accepted but the record could not be looked up (HTTP ${response.statusCode}): ${lastError ?: ""}",
                    accepted = true
                )
            } else {
                serverIdResult(response.asJSONObject().opt(Constants.ID), "looking up").let {
                    if (it.outcome == Outcome.SUCCESS) it else ReplayResult(it.outcome, error = it.error, accepted = true)
                }
            }
        } catch (e: IOException) {
            ReplayResult(Outcome.TRANSPORT_ERROR, error = e.message ?: e.toString(), accepted = true)
        } catch (e: JSONException) {
            ReplayResult(Outcome.TRANSPORT_ERROR, error = "Upsert accepted but the lookup answer is unusable: ${e.message}", accepted = true)
        }
    }

    private fun lookupRequest(syncManager: SyncManager, sobjectType: String, externalId: String) =
        RestRequest.getRequestForRetrieve(
            syncManager.apiVersion, sobjectType, "$externalIdFieldName/${encodePathSegment(externalId)}", listOf(Constants.ID)
        )

    /** Answer of [lookupDestination] */
    internal class Destination(val kind: DestinationKind, val id: String? = null, val error: String? = null)

    internal enum class DestinationKind {
        /** An existing record has this external id: [Destination.id] */
        FOUND,

        /** No record has it (404): an upsert would create one */
        NOT_FOUND,

        /** Record-level error other than 404 (300, 403...): the destination is unknown */
        INCONCLUSIVE,

        /** The request failed like any transport failure (5xx, 401, 429...), or a 2xx answer has no usable id */
        TRANSPORT_ERROR
    }

    /**
     * Finds which record an upsert of [externalId] would hit, with the same lookup as for a 204
     * answer, without writing anything.
     *
     * @throws IOException if the request cannot be sent
     */
    @Throws(IOException::class)
    internal fun lookupDestination(syncManager: SyncManager, sobjectType: String, externalId: String): Destination {
        val response = syncManager.sendSyncWithMobileSyncUserAgent(lookupRequest(syncManager, sobjectType, externalId))
        if (!response.isSuccess) {
            if (response.statusCode == HttpURLConnection.HTTP_NOT_FOUND) {
                return Destination(DestinationKind.NOT_FOUND)
            }
            lastError = response.asString()
            val failure = result(response.statusCode)
            return Destination(
                if (failure.outcome == Outcome.TRANSPORT_ERROR) DestinationKind.TRANSPORT_ERROR else DestinationKind.INCONCLUSIVE,
                error = failure.error
            )
        }
        val id = try {
            response.asJSONObject().opt(Constants.ID)
        } catch (e: JSONException) {
            null
        }
        return if (id is String && id.isNotBlank()) {
            Destination(DestinationKind.FOUND, id = id)
        } else {
            // A 2xx answer that does not tell the record is as unusable as a failed request
            Destination(DestinationKind.TRANSPORT_ERROR, error = "No valid id in the lookup answer")
        }
    }

    /**
     * Result of [checkConflict]
     *
     * @property outcome [Outcome.SUCCESS] when the comparison was done, [Outcome.RECORD_ERROR] when the server rejected the
     * retrieve for that record, [Outcome.TRANSPORT_ERROR] when the retrieve failed like any transient failure
     * @property conflict With [Outcome.SUCCESS]: true if the server record changed after the last sync down (or was deleted)
     * @property remoteDeleted With a conflict: the server record does not exist anymore
     * @property error For a failure, the error body returned by the server (or a description)
     */
    internal class ConflictResult(
        val outcome: Outcome,
        val conflict: Boolean = false,
        val remoteDeleted: Boolean = false,
        val error: String? = null
    )

    /**
     * Per-record conflict check of an UPDATE or DELETE entry (merge mode `LEAVE_IF_CHANGED`): one retrieve of
     * [modificationDateFieldName], then the comparison of the flag-based sync up ([isNewerThanServer]) with the
     * date of the record soup. Unlike the flag-based check, a failed retrieve is not read as "not newer": it is
     * classified like any other request (404 = deleted on the server, 4xx = record-level error, 5xx / transport
     * = transient). IOException (no response) propagates.
     *
     * @param syncManager The sync manager
     * @param sobjectType Type of the record
     * @param recordId Server id of the record
     * @param localModDate Value of the modification date field in the record soup, null if unknown (passes)
     * @param isDelete True for a DELETE entry (a record already gone on the server is not a conflict)
     */
    @Throws(JSONException::class, IOException::class)
    internal fun checkConflict(
        syncManager: SyncManager,
        sobjectType: String,
        recordId: String,
        localModDate: String?,
        isDelete: Boolean
    ): ConflictResult {
        lastError = null
        val response = syncManager.sendSyncWithMobileSyncUserAgent(conflictLookupRequest(syncManager, sobjectType, recordId))
        if (!response.isSuccess) lastError = response.asString()
        return conflictResult(response.statusCode, response.asString(), localModDate, isDelete)
    }

    /**
     * The result of a retrieve of the modification date, from its status and body (the answer of a request sent alone
     * or a sub-response of a batch): compared with [localModDate] when it is a success, classified like any request otherwise
     */
    internal fun conflictResult(statusCode: Int, body: String?, localModDate: String?, isDelete: Boolean): ConflictResult {
        val remote = if (RestResponse.isSuccess(statusCode)) {
            val date = try {
                JSONObject(body ?: "").opt(modificationDateFieldName)
            } catch (e: JSONException) {
                null
            }
            if (date !is String || date.isBlank()) {
                // Like the flag-based check: a server date that cannot be read is not newer than the local one
                return ConflictResult(Outcome.SUCCESS, conflict = true)
            }
            RecordModDate(date, false)
        } else {
            val failure = classify(statusCode, body)
            if (!failure.isRecordGone) {
                return ConflictResult(failure.outcome, error = failure.error)
            }
            RecordModDate(null, true)
        }
        val newer = isNewerThanServer(RecordModDate(localModDate, isDelete), remote)
        return ConflictResult(Outcome.SUCCESS, conflict = !newer, remoteDeleted = remote.isDeleted)
    }

    /** A success must come with a nonblank string id: anything else is treated like an unusable answer */
    private fun serverIdResult(id: Any?, action: String): ReplayResult =
        if (id is String && id.isNotBlank()) {
            ReplayResult(Outcome.SUCCESS, serverId = id)
        } else {
            ReplayResult(Outcome.TRANSPORT_ERROR, error = "No valid id returned when $action the record: $id")
        }

    private fun encodePathSegment(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** Classifies the status of a request, using the error body kept by the base class */
    private fun result(statusCode: Int): ReplayResult = classify(statusCode, lastError)

    /** Classifies a status and the error body of a request or of a sub-request of a batch: the one place that decides */
    internal fun classify(statusCode: Int, error: String?): ReplayResult {
        if (RestResponse.isSuccess(statusCode)) {
            return ReplayResult(Outcome.SUCCESS)
        }
        val errorCode = errorCodeOf(error)
        // Only a clear rejection of this record lets the sync go on; auth, timeout, throttling and
        // server errors may hit every entry, so they stop the sync
        val transport = statusCode >= HttpURLConnection.HTTP_INTERNAL_ERROR ||
            statusCode == HttpURLConnection.HTTP_UNAUTHORIZED ||
            statusCode == HttpURLConnection.HTTP_CLIENT_TIMEOUT ||
            statusCode == HTTP_TOO_MANY_REQUESTS ||
            (statusCode == HttpURLConnection.HTTP_FORBIDDEN && error?.contains(REQUEST_LIMIT_EXCEEDED) == true)
        return ReplayResult(
            if (transport) Outcome.TRANSPORT_ERROR else Outcome.RECORD_ERROR,
            error = error ?: "HTTP $statusCode",
            httpStatus = statusCode,
            errorCode = errorCode
        )
    }

    /** The `errorCode` of the first error of a REST error body (`[{"errorCode":"...","message":"..."}]`), or null */
    private fun errorCodeOf(body: String?): String? {
        if (body.isNullOrBlank()) return null
        return try {
            if (body.trimStart().startsWith("[")) {
                JSONArray(body).optJSONObject(0)?.optString("errorCode")
            } else {
                JSONObject(body).optString("errorCode")
            }?.takeIf { it.isNotEmpty() }
        } catch (e: JSONException) {
            null
        }
    }

    companion object {
        private const val TAG = "QueueSyncUpTarget"
        const val ON_PERMANENT_ERROR = "onPermanentError"
        const val MAX_ATTEMPTS = "maxAttempts"

        /** Key of [maxBatchSize] in the JSON of the target and of a sync config */
        const val MAX_BATCH_SIZE_KEY = "maxBatchSize"

        /** Composite requests hold at most 25 sub-requests */
        const val MAX_BATCH_SIZE = 25

        /** Default of [maxBatchSize] (test seam: suites that stub single requests pin it to 1) */
        @Volatile
        internal var defaultMaxBatchSize = MAX_BATCH_SIZE
        private const val NOT_FOUND = "NOT_FOUND"
        private const val ENTITY_IS_DELETED = "ENTITY_IS_DELETED"

        /** Most significant digits a floating-point external id may have to be preserved by the JSON round trip */
        private const val MAX_FLOATING_DIGITS = 15
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val REQUEST_LIMIT_EXCEEDED = "REQUEST_LIMIT_EXCEEDED"
    }
}
