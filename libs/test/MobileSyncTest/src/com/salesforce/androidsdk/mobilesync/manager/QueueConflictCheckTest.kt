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

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.salesforce.androidsdk.mobilesync.app.MobileSyncSDKManager
import com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest.FakeRestClient
import com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest.Reply
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget.PermanentErrorPolicy
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.target.SyncUpTarget
import com.salesforce.androidsdk.mobilesync.util.SyncOptions
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.mobilesync.util.SyncState.MergeMode
import com.salesforce.androidsdk.mobilesync.util.SyncUpdateCallbackQueue
import com.salesforce.androidsdk.rest.RestRequest.RestMethod
import com.salesforce.androidsdk.smartstore.store.IndexSpec
import com.salesforce.androidsdk.smartstore.store.QuerySpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import org.json.JSONArray
import com.salesforce.androidsdk.mobilesync.manager.SyncManager.MobileSyncException
import org.junit.Assert.fail
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * Tests of the per-record conflict check of the sync up change queue (`LEAVE_IF_CHANGED`).
 * Network-free: requests go to a fake rest client, records live in a global store.
 */
@RunWith(AndroidJUnit4::class)
class QueueConflictCheckTest {

    private lateinit var store: SmartStore
    private lateinit var manager: SyncManager
    private lateinit var client: FakeRestClient

    @Before
    fun setUp() {
        // These suites stub single requests: batching is covered by QueueBatchedReplayTest
        QueueSyncUpTarget.defaultMaxBatchSize = 1
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
        store = MobileSyncSDKManager.getInstance().getGlobalSmartStore(DB_NAME)
        manager = SyncManager.getInstance(null, null, store)
        client = FakeRestClient()
        manager.restClient = client
        registerRecordSoup(ACCOUNTS)
        registerRecordSoup(CONTACTS)
    }

    @After
    fun tearDown() {
        QueueSyncUpTarget.defaultMaxBatchSize = QueueSyncUpTarget.MAX_BATCH_SIZE
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
    }

    // region Comparison (criteria 1, 2, 3, 14, 15)

    @Test
    fun test_givenServerNewer_whenUpdateEntryUnderLeaveIfChanged_thenParkedWithConflictErrorNoPatch() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = serverDate(NEWER_TS)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("GET Account/001R?fields=LastModifiedDate"), client.requestLines())
        val entry = queueEntries().getJSONObject(0)
        assertEquals("PARKED", entry.getString(SyncQueue.STATUS))
        assertEquals(CONFLICT_ERROR, entry.getString(SyncQueue.LAST_ERROR))
        assertEquals(1, entry.getInt(SyncQueue.ATTEMPTS))
        val record = findRecord(ACCOUNTS, "001R")!!
        assertTrue(record.getBoolean(SyncTarget.LOCALLY_UPDATED))
        assertTrue(record.getBoolean(SyncTarget.LOCAL))
        assertEquals(CONFLICT_ERROR, record.getString(SyncTarget.LAST_ERROR))
    }

    @Test
    fun test_givenRejectedModificationDateInChanges_whenUpdateEntry_thenConflictCheckStillUsesLastSyncDownValue() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        try {
            manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1").put("LastModifiedDate", NEWER_TS))
            fail("updateLocal must reject the modification date")
        } catch (e: MobileSyncException) {
            // expected
        }
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        assertEquals(LOCAL_TS, findRecord(ACCOUNTS, "001R")!!.getString("LastModifiedDate"))
        client.responder = serverDate(NEWER_TS)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("GET Account/001R?fields=LastModifiedDate"), client.requestLines())
        assertEquals("PARKED", queueEntries().getJSONObject(0).getString(SyncQueue.STATUS))
    }

    @Test
    fun test_givenServerNotNewer_whenUpdateEntryUnderLeaveIfChanged_thenPatchSentEntryRemoved() {
        for ((i, serverTs) in listOf(LOCAL_TS, OLDER_TS).withIndex()) {
            val id = "001R$i"
            insertCleanRecord(ACCOUNTS, id, LOCAL_TS)
            manager.updateLocal(ACCOUNTS, id, JSONObject().put("Name", "r1"))
            client.requests.clear()
            client.responder = serverDate(serverTs)

            val sync = runQueueSync()

            assertEquals(SyncState.Status.DONE, sync.status)
            assertEquals(listOf("GET Account/$id?fields=LastModifiedDate", "PATCH Account/$id"), client.requestLines())
            assertEquals(0, queueEntries().length())
            assertFalse(findRecord(ACCOUNTS, id)!!.getBoolean(SyncTarget.LOCAL))
        }
    }

    @Test
    fun test_givenDeleteEntry_whenServerNewerOrOlder_thenParkedOrSent() {
        insertCleanRecord(ACCOUNTS, "001D", LOCAL_TS)
        manager.deleteLocal(ACCOUNTS, "001D")
        client.responder = serverDate(NEWER_TS)

        val newer = runQueueSync()

        assertEquals(SyncState.Status.DONE, newer.status)
        assertEquals(listOf("GET Account/001D?fields=LastModifiedDate"), client.requestLines())
        assertEquals(listOf("PARKED"), statuses())
        assertEquals(CONFLICT_ERROR, queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR))
        unparkAndSkip()
        client.requests.clear()
        client.responder = serverDate(OLDER_TS)
        // Without the marker the entry would conflict again: reset it to test the "older" case
        val entry = queueEntries().getJSONObject(0)
        entry.remove(SyncQueue.SKIP_CONFLICT_CHECK)
        store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))

        val older = runQueueSync()

        assertEquals(SyncState.Status.DONE, older.status)
        assertEquals(listOf("GET Account/001D?fields=LastModifiedDate", "DELETE Account/001D"), client.requestLines())
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "001D"))
    }

    @Test
    fun test_givenMissingLocalDate_whenUpdateEntry_thenNoFetchAndSent() {
        insertCleanRecord(ACCOUNTS, "001R", null)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = serverDate(NEWER_TS)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001R"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenMissingLocalDate_whenDeleteEntryAnd404_thenCompletesLocally() {
        insertCleanRecord(ACCOUNTS, "001D", null)
        manager.deleteLocal(ACCOUNTS, "001D")
        client.responder = { Reply(404, """[{"errorCode":"NOT_FOUND","message":"gone"}]""") }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("DELETE Account/001D"), client.requestLines())
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "001D"))
    }

    @Test
    fun test_givenCustomModificationDateField_whenCheck_thenUsedForBothSides() {
        insertCleanRecord(ACCOUNTS, "001R", null, extra = mapOf("ModX" to LOCAL_TS))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { if (it.method == RestMethod.GET) Reply(200, """{"ModX":"$NEWER_TS"}""") else null }

        val sync = runQueueSync(QueueSyncUpTarget(modificationDateFieldName = "ModX"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("GET Account/001R?fields=ModX"), client.requestLines())
        assertEquals(listOf("PARKED"), statuses())
    }

    // endregion

    // region When the check does not run (criteria 4, 5, 6, 16, 26b)

    @Test
    fun test_givenOverwrite_whenSyncUp_thenNoRetrieveEntrySent() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = serverDate(NEWER_TS)

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(emptyList(), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001R"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCreateEntries_whenSyncUp_thenNoRetrieve() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        manager.createLocal(ACCOUNTS, account("local_2").put("ExtId__c", "ext-2"))
        client.responder = { if (it.method == RestMethod.GET) Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""") else null }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(client.requests.none { it.method == RestMethod.GET && it.path.contains("fields=LastModifiedDate") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenLocalIdDelete_whenSyncUp_thenNoRetrieveRecordRemoved() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        seedDelete(ACCOUNTS, "local_1")
        client.nextIds.add("001N1")

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(client.requests.none { it.method == RestMethod.GET })
        assertNull(findRecord(ACCOUNTS, "local_1"))
    }

    @Test
    fun test_givenUpsertOntoCachedRowInSameRun_whenUpdatedAfter_thenNoRetrieve() {
        // The cached row has a baseline older than the server date: without the "created in this run" exemption the
        // second edit would be fetched and conflict
        insertCleanRecord(ACCOUNTS, "001E", LOCAL_TS, mapOf("ExtId__c" to "ext-1"))
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Phone", "p"))
        client.responder = { if (it.method == RestMethod.PATCH && it.path.endsWith("ExtId__c/ext-1")) Reply(201, """{"id":"001E","success":true}""") else serverDate(NEWER_TS)(it) }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(client.requests.none { it.method == RestMethod.GET })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenLegacyUpdateOnTempIdCarryingModificationDate_whenUpsertOntoCachedRowReplayed_thenCachedDateRestored() {
        insertCleanRecord(ACCOUNTS, "001E", LOCAL_TS, mapOf("ExtId__c" to "ext-1"))
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Phone", "p"))
        // A queue written before the rejection existed: the queued edit carries a date
        val legacy = queueEntries().getJSONObject(1)
        legacy.getJSONObject(SyncQueue.CHANGES).put("LastModifiedDate", FAR_FUTURE_TS)
        store.update(SyncQueue.QUEUE_SOUP, legacy, legacy.getLong(SmartStore.SOUP_ENTRY_ID), false)
        client.responder = { if (it.method == RestMethod.PATCH && it.path.endsWith("ExtId__c/ext-1")) Reply(201, """{"id":"001E","success":true}""") else null }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(LOCAL_TS, findRecord(ACCOUNTS, "001E")!!.getString("LastModifiedDate"))
    }

    @Test
    fun test_givenCreateCarryingModificationDate_whenCreatedThenUpdatedNextRun_thenNoDateKeptAndNoRetrieve() {
        manager.createLocal(ACCOUNTS, account("local_1").put("LastModifiedDate", FAR_FUTURE_TS))
        client.nextIds.add("001N1")
        runQueueSync()
        assertFalse(findRecord(ACCOUNTS, "001N1")!!.has("LastModifiedDate"))
        manager.updateLocal(ACCOUNTS, "001N1", JSONObject().put("Phone", "p"))
        client.requests.clear()
        client.responder = serverDate(NEWER_TS)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001N1"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenUpsertCarryingModificationDateOnCachedRecord_whenUpdatedNextRun_thenCachedDateIsTheBaseline() {
        insertCleanRecord(ACCOUNTS, "001E", LOCAL_TS, mapOf("ExtId__c" to "ext-1"))
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1").put("LastModifiedDate", FAR_FUTURE_TS))
        client.responder = { if (it.method == RestMethod.PATCH) Reply(201, """{"id":"001E","success":true}""") else null }
        runQueueSync(QueueSyncUpTarget("ExtId__c"))
        assertEquals(LOCAL_TS, findRecord(ACCOUNTS, "001E")!!.getString("LastModifiedDate"))
        manager.updateLocal(ACCOUNTS, "001E", JSONObject().put("Phone", "p"))
        client.requests.clear()
        client.responder = serverDate(NEWER_TS)

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("GET Account/001E?fields=LastModifiedDate"), client.requestLines())
        assertEquals("PARKED", queueEntries().getJSONObject(0).getString(SyncQueue.STATUS))
    }

    @Test
    fun test_givenRetriedEntry_whenSyncUp_thenSentWithoutRetrieveAndMarkerGoneWithEntry() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = serverDate(NEWER_TS)
        runQueueSync()
        assertEquals(listOf("PARKED"), statuses())
        client.requests.clear()
        val sequence = queueEntries().getJSONObject(0).getLong(SyncQueue.SEQUENCE)

        manager.retryParkedEntries(listOf(sequence))
        assertTrue(queueEntries().getJSONObject(0).getBoolean(SyncQueue.SKIP_CONFLICT_CHECK))
        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001R"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    // endregion

    // region Parking (criteria 7, 8, 9, 10, 11)

    @Test
    fun test_given404OnCheck_whenUpdateEntry_thenParkedAsDeletedOnServer() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { if (it.method == RestMethod.GET) Reply(404, NOT_FOUND) else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, client.requests.size)
        assertEquals(DELETED_ERROR, queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR))
        assertEquals(listOf("PARKED"), statuses())
    }

    @Test
    fun test_given404OnCheck_whenDeleteEntry_thenSuccessWithoutDeleteRequest() {
        insertCleanRecord(ACCOUNTS, "001D", LOCAL_TS)
        manager.deleteLocal(ACCOUNTS, "001D")
        client.responder = { if (it.method == RestMethod.GET) Reply(404, NOT_FOUND) else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("GET Account/001D?fields=LastModifiedDate"), client.requestLines())
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "001D"))
    }

    @Test
    fun test_givenConflictUnderStop_whenSyncUp_thenParkedAndSyncContinues() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        insertCleanRecord(ACCOUNTS, "001S", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "s1"))
        client.responder = { if (it.path.contains("001R")) Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""") else if (it.method == RestMethod.GET) Reply(200, """{"LastModifiedDate":"$OLDER_TS"}""") else null }

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PARKED"), statuses())
        assertTrue(client.requestLines().contains("PATCH Account/001S"))
    }

    @Test
    fun test_givenConflict_whenSyncUp_thenDependantsParkedAndOthersSent() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        insertCleanRecord(ACCOUNTS, "001S", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "r2"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "001R"))
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "s1"))
        client.responder = { if (it.path.contains("001R")) Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""") else if (it.method == RestMethod.GET) Reply(200, """{"LastModifiedDate":"$OLDER_TS"}""") else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("GET Account/001R?fields=LastModifiedDate", "GET Account/001S?fields=LastModifiedDate", "PATCH Account/001S"), client.requestLines())
        assertEquals(listOf("PARKED", "PARKED", "PARKED"), statuses())
        val entries = queueEntries()
        assertTrue(entries.getJSONObject(1).isNull(SyncQueue.LAST_ERROR)) // dependant: status only
    }

    @Test
    fun test_givenTwoUpdatesOfOneRecord_whenServerOlder_thenOneRetrieveBothSentInOrder() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "r2"))
        client.responder = serverDate(OLDER_TS)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("GET Account/001R?fields=LastModifiedDate", "PATCH Account/001R", "PATCH Account/001R"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    // endregion

    // region Failed check (criteria 12, 13)

    @Test
    fun test_givenRecordLevelErrorOnCheck_whenPark_thenEntryParkedWithError() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { if (it.method == RestMethod.GET) Reply(400, INVALID_FIELD) else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, client.requests.size)
        val entry = queueEntries().getJSONObject(0)
        assertEquals("PARKED", entry.getString(SyncQueue.STATUS))
        assertTrue(entry.getString(SyncQueue.LAST_ERROR).contains("INVALID_FIELD"))
    }

    @Test
    fun test_givenRecordLevelErrorOnCheck_whenStop_thenSyncFailsEntryPending() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { if (it.method == RestMethod.GET) Reply(400, INVALID_FIELD) else null }

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(listOf("PENDING"), statuses())
        assertEquals(1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenTransientErrorOnCheck_whenSyncUp_thenSyncFailsEntryPendingNothingParked() {
        for ((i, reply) in listOf<Reply?>(Reply(500, "[]"), null).withIndex()) {
            val id = "001T$i"
            insertCleanRecord(ACCOUNTS, id, LOCAL_TS)
            manager.updateLocal(ACCOUNTS, id, JSONObject().put("Name", "n"))
            client.responder = { if (reply == null) throw IOException("offline") else reply }

            val sync = runQueueSync()

            assertEquals(SyncState.Status.FAILED, sync.status)
            assertEquals(listOf("PENDING"), statuses())
            assertEquals(1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
            store.delete(SyncQueue.QUEUE_SOUP, queueEntries().getJSONObject(0).getLong(SmartStore.SOUP_ENTRY_ID))
        }
    }

    @Test
    fun test_givenSuccessfulAnswerWithoutDate_whenCheck_thenConflictParked() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { if (it.method == RestMethod.GET) Reply(200, "{}") else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PARKED"), statuses())
        assertEquals("Server record changed since the last sync down", queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR))
        assertEquals(1, client.requests.size)
    }

    @Test
    fun test_givenEntryDroppedWhileConflictFetchInFlight_whenFetchPasses_thenNothingSent() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = serverDate(OLDER_TS)
        // A sync down in OVERWRITE saves the record and drops its entries while the fetch is in flight
        client.onRequest = { request ->
            if (request.method == RestMethod.GET) SyncQueue.dropEntries(store, ACCOUNTS, listOf("001R"))
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("GET Account/001R?fields=LastModifiedDate"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenEntryDroppedDuringFetch_whenLaterEditOfSameIdInOtherSoup_thenStillChecked() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        insertCleanRecord(CONTACTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(CONTACTS, "001R", JSONObject().put("Name", "r2"))
        client.responder = serverDate(NEWER_TS)
        client.onRequest = { request ->
            if (request.method == RestMethod.GET) {
                client.onRequest = null
                SyncQueue.dropEntries(store, ACCOUNTS, listOf("001R"))
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(client.requests.none { it.method == RestMethod.PATCH })
        assertEquals(listOf("PARKED"), statuses())
    }

    @Test
    fun test_givenEntryDroppedAndFetchThrows_whenSyncUp_thenRunNotFailed() {
        insertCleanRecord(ACCOUNTS, "001R", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = {
            SyncQueue.dropEntries(store, ACCOUNTS, listOf("001R"))
            throw IOException("offline")
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, queueEntries().length())
    }

    // endregion

    // region Helpers

    private fun serverDate(ts: String): (com.salesforce.androidsdk.rest.RestRequest) -> Reply? = {
        if (it.method == RestMethod.GET) Reply(200, """{"attributes":{"type":"Account"},"LastModifiedDate":"$ts"}""") else null
    }

    /** Unparks everything and marks the entries as retried (what the retry API does) */
    private fun unparkAndSkip() {
        val sequences = SyncQueue.parkedEntries(store).map { it.getLong(SyncQueue.SEQUENCE) }
        manager.retryParkedEntries(sequences)
    }

    private fun statuses(): List<String> = queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getString(SyncQueue.STATUS) } }

    private fun runQueueSync(
        target: QueueSyncUpTarget = QueueSyncUpTarget(),
        options: SyncOptions = SyncOptions.optionsForSyncUp(emptyList(), MergeMode.LEAVE_IF_CHANGED),
    ): SyncState {
        val sync = manager.createSyncUp(target as SyncUpTarget, options, SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        while (true) {
            val state = callbacks.getNextSyncUpdate(sync.id)
            if (state.status != SyncState.Status.RUNNING && state.status != SyncState.Status.NEW) return state
        }
    }

    /**
     * Queues a DELETE of an unsent record the way a write made before deleteLocal removed unsent records would have:
     * the row is flagged deleted and a DELETE entry follows its CREATE (deleteLocal itself now removes such a record).
     */
    private fun seedDelete(soupName: String, id: String) {
        val row = findRecord(soupName, id)!!
        row.put(SyncTarget.LOCAL, true)
        row.put(SyncTarget.LOCALLY_DELETED, true)
        store.update(soupName, row, row.getLong(SmartStore.SOUP_ENTRY_ID))
        val entry = JSONObject()
            .put(SyncQueue.SEQUENCE, 0L)
            .put(SyncQueue.SOUP_NAME, soupName)
            .put(SyncQueue.RECORD_ID, id)
            .put(SyncQueue.SOBJECT_TYPE, row.getJSONObject("attributes").getString("type"))
            .put(SyncQueue.KIND, "DELETE")
            .put(SyncQueue.STATUS, "PENDING")
            .put(SyncQueue.ATTEMPTS, 0)
        val created = store.create(SyncQueue.QUEUE_SOUP, entry, false)
        created.put(SyncQueue.SEQUENCE, created.getLong(SmartStore.SOUP_ENTRY_ID))
        store.update(SyncQueue.QUEUE_SOUP, created, created.getLong(SmartStore.SOUP_ENTRY_ID), false)
    }

    private fun findRecord(soupName: String, id: String): JSONObject? {
        val rows = store.query(QuerySpec.buildExactQuerySpec(soupName, "Id", id, null, null, 10), 0)
        return rows.optJSONObject(0)
    }

    private fun queueEntries(): JSONArray = store.query(
        QuerySpec.buildAllQuerySpec(SyncQueue.QUEUE_SOUP, SyncQueue.SEQUENCE, QuerySpec.Order.ascending, 100),
        0
    )

    private fun insertCleanRecord(soup: String, id: String, modDate: String?, extra: Map<String, String> = emptyMap()) {
        val record = JSONObject()
            .put("Id", id)
            .put("Name", "name-$id")
            .put("attributes", JSONObject().put("type", "Account"))
            .put(SyncTarget.LOCAL, false)
            .put(SyncTarget.LOCALLY_CREATED, false)
            .put(SyncTarget.LOCALLY_UPDATED, false)
            .put(SyncTarget.LOCALLY_DELETED, false)
        if (modDate != null) record.put("LastModifiedDate", modDate)
        extra.forEach { (k, v) -> record.put(k, v) }
        store.create(soup, record)
    }

    private fun registerRecordSoup(name: String) {
        store.registerSoup(
            name,
            arrayOf(
                IndexSpec("Id", SmartStore.Type.string),
                IndexSpec("Name", SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCALLY_CREATED, SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCALLY_UPDATED, SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCALLY_DELETED, SmartStore.Type.string),
            )
        )
    }

    private fun account(id: String) = JSONObject()
        .put("Id", id)
        .put("Name", "name-$id")
        .put("attributes", JSONObject().put("type", "Account"))

    private fun contact(id: String) = JSONObject()
        .put("Id", id)
        .put("LastName", "last-$id")
        .put("attributes", JSONObject().put("type", "Contact"))

    companion object {
        private const val DB_NAME = "queueConflictCheckTestDb"
        private const val ACCOUNTS = "accounts"
        private const val CONTACTS = "contacts"
        private const val OLDER_TS = "2024-01-01T10:00:00.000+0000"
        private const val LOCAL_TS = "2024-01-02T10:00:00.000+0000"
        private const val FAR_FUTURE_TS = "2030-01-01T00:00:00.000+0000"
        private const val NEWER_TS = "2024-01-03T10:00:00.000+0000"
        private const val CONFLICT_ERROR = "Server record changed since the last sync down"
        private const val DELETED_ERROR = "Server record was deleted"
        private const val NOT_FOUND = """[{"errorCode":"NOT_FOUND","message":"The requested resource does not exist"}]"""
        private const val INVALID_FIELD = """[{"errorCode":"INVALID_FIELD","message":"No such column"}]"""
    }

    // endregion
}
