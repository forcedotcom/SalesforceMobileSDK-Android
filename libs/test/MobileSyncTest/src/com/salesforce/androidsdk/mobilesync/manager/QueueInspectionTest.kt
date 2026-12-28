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
import com.salesforce.androidsdk.rest.RestRequest
import com.salesforce.androidsdk.mobilesync.app.MobileSyncSDKManager
import com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest.FakeRestClient
import com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest.Reply
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.target.SyncUpTarget
import com.salesforce.androidsdk.mobilesync.util.SyncOptions
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.mobilesync.util.SyncUpdateCallbackQueue
import com.salesforce.androidsdk.smartstore.store.IndexSpec
import com.salesforce.androidsdk.smartstore.store.QuerySpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tests of the queue inspection API of [SyncManager]: listParkedEntries, retryParkedEntries, discardParkedEntries.
 * Network-free: requests go to a fake rest client, records live in a global store.
 */
@RunWith(AndroidJUnit4::class)
class QueueInspectionTest {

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

    // region listParkedEntries (criterion 18)

    @Test
    fun test_givenParkedAndPendingEntries_whenList_thenOnlyParkedInSequenceOrder() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        insertCleanRecord(ACCOUNTS, "001C")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b"))
        manager.updateLocal(ACCOUNTS, "001C", JSONObject().put("Name", "c"))
        client.responder = { if (it.path.endsWith("001B")) null else Reply(400, REJECTED) }
        runQueueSync()
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Phone", "p")) // pending

        val parked = manager.listParkedEntries()

        assertEquals(2, parked.size)
        assertEquals(listOf("001A", "001C"), parked.map { it.getString(SyncQueue.RECORD_ID) })
        assertTrue(parked[0].getLong(SyncQueue.SEQUENCE) < parked[1].getLong(SyncQueue.SEQUENCE))
        assertEquals("PARKED", parked[0].getString(SyncQueue.STATUS))
        assertEquals("UPDATE", parked[0].getString(SyncQueue.KIND))
        assertEquals(ACCOUNTS, parked[0].getString(SyncQueue.SOUP_NAME))
        assertEquals("Account", parked[0].getString(SyncQueue.SOBJECT_TYPE))
        assertEquals("a", parked[0].getJSONObject(SyncQueue.CHANGES).getString("Name"))
        assertFalse(parked[0].isNull(SyncQueue.LAST_ERROR))
        assertEquals(1, parked[0].getInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenNoParkedEntries_whenList_thenEmpty() {
        assertEquals(0, manager.listParkedEntries().size)
        insertCleanRecord(ACCOUNTS, "001A")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a"))
        assertEquals(0, manager.listParkedEntries().size)
    }

    @Test
    fun test_givenNoQueueSoup_whenList_thenEmpty() {
        store.dropSoup(SyncQueue.QUEUE_SOUP)

        assertEquals(0, manager.listParkedEntries().size)
    }

    // endregion

    // region retryParkedEntries (criteria 19, 20, 21, 25, 26)

    @Test
    fun test_givenParkedRootAndDependant_whenRetryRoot_thenBothPendingRootSkipsCheckAndNextSyncSendsInOrder() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "r2"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        assertEquals(listOf("PARKED", "PARKED"), statuses())
        val parked = manager.listParkedEntries()
        client.requests.clear()
        client.responder = null

        manager.retryParkedEntries(listOf(parked[0].getLong(SyncQueue.SEQUENCE)))

        val entries = queueEntries()
        assertEquals(listOf("PENDING", "PENDING"), statuses())
        assertEquals(0, entries.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals(0, entries.getJSONObject(1).getInt(SyncQueue.ATTEMPTS))
        assertTrue(entries.getJSONObject(0).getBoolean(SyncQueue.SKIP_CONFLICT_CHECK))
        assertFalse(entries.getJSONObject(1).optBoolean(SyncQueue.SKIP_CONFLICT_CHECK, false))
        assertFalse(entries.getJSONObject(0).isNull(SyncQueue.LAST_ERROR)) // kept until the next failure

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001R"), client.requestLines())
        assertEquals("r1", client.requests[0].getRequestBodyAsJson().getString("Name"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenParkedDependantOnly_whenRetried_thenPendingThenParkedAgainByNextReplayWithoutRequest() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "r2"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        val parked = manager.listParkedEntries()
        client.requests.clear()
        client.responder = null

        manager.retryParkedEntries(listOf(parked[1].getLong(SyncQueue.SEQUENCE)))

        assertEquals(listOf("PARKED", "PENDING"), statuses())
        val sync = runQueueSync()
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.size)
        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenUnknownOrPendingSequence_whenRetry_thenErrorAndNothingChanged() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001S")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "s1")) // pending
        val before = queueEntries().toString()
        val parkedSequence = manager.listParkedEntries()[0].getLong(SyncQueue.SEQUENCE)
        val pendingSequence = queueEntries().getJSONObject(1).getLong(SyncQueue.SEQUENCE)

        for (bad in listOf(999L, pendingSequence)) {
            try {
                manager.retryParkedEntries(listOf(parkedSequence, bad))
                fail("expected MobileSyncException for $bad")
            } catch (e: SyncManager.MobileSyncException) {
                // expected
            }
            assertEquals(before, queueEntries().toString())
        }
    }

    @Test
    fun test_givenEmptyList_whenRetryOrDiscard_thenNoOp() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        val before = queueEntries().toString()

        manager.retryParkedEntries(emptyList())
        manager.discardParkedEntries(emptyList())

        assertEquals(before, queueEntries().toString())
    }

    @Test
    fun test_givenReplayWhoseListWasReadBeforeDiscard_whenEntryDiscarded_thenSkippedWithoutRequestOrError() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001W")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "x"))
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "w"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "y"))
        client.responder = { if (it.path.endsWith("001R")) Reply(400, REJECTED) else null }
        // The rejection of the first entry parks the third one (read as pending by the replay); it is discarded
        // while the second entry is being sent, before the replay reaches it
        client.onRequest = { request ->
            if (request.path.endsWith("001W")) {
                val parked = manager.listParkedEntries()
                assertEquals(2, parked.size)
                manager.discardParkedEntries(listOf(parked[1].getLong(SyncQueue.SEQUENCE)))
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001W"), client.requestLines())
        assertEquals(listOf("PARKED"), statuses())
    }

    @Test
    fun test_givenRetryRightAfterTheReplayReadTheQueue_whenNewerEntryPending_thenNewerNotSentBeforeOlder() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "old1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "old2"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        assertEquals(listOf("PARKED", "PARKED"), statuses())
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "newer"))
        client.requests.clear()
        client.responder = { null }
        // The app retries the older entries while the replay starts: the newer one must still wait for them
        QueueSyncUpTask.afterQueueRead = {
            QueueSyncUpTask.afterQueueRead = null
            manager.retryParkedEntries(manager.listParkedEntries().map { it.getLong(SyncQueue.SEQUENCE) })
        }
        try {
            val sync = runQueueSync()

            assertEquals(SyncState.Status.DONE, sync.status)
            // The newer entry waits for this run (not parked: nothing is left for the app to retry)
            assertEquals(emptyList<String>(), client.requestLines())
            assertEquals(listOf("PENDING", "PENDING", "PENDING"), statuses())
        } finally {
            QueueSyncUpTask.afterQueueRead = null
        }

        // The next run sends them in order
        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001R", "PATCH Account/001R"), client.requestLines())
        assertEquals(listOf("old1", "old2", "newer"), client.requests.map { r -> r.getRequestBodyAsJson().let { j -> j.optString("Name").ifEmpty { j.optString("Phone") } } })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenBlockerRetriedAfterItWasLoaded_whenNextEditDeferred_thenKeptPendingAndSentInOrderNextRun() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001W")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "a"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // A parked
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "u"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "b"))
        client.requests.clear()
        client.responder = { null }
        // A is loaded as a blocker when the replay reaches the first pending entry; it is retried while that entry is sent
        client.onRequest = { request ->
            if (request.path.endsWith("001W")) {
                client.onRequest = null
                manager.retryParkedEntries(manager.listParkedEntries().map { it.getLong(SyncQueue.SEQUENCE) })
            }
        }

        val first = runQueueSync()

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(listOf("PATCH Account/001W"), client.requestLines())
        assertEquals(listOf("PENDING", "PENDING"), statuses())

        client.requests.clear()
        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001R"), client.requestLines())
        assertEquals(listOf("a", "b"), client.requests.map { it.getRequestBodyAsJson().getString("Name") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenChainOfDependants_whenBlockerRetriedBeforeLoad_thenWholeChainWaitsAndIsSentInOrder() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "a"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // A parked
        manager.createLocal(CONTACTS, contact("local_b").put("AccountId", "001R")) // B refers to A
        manager.createLocal(ACCOUNTS, account("local_c").put("Description", "local_b")) // C refers to B
        client.requests.clear()
        client.nextIds.add("003B")
        client.nextIds.add("001C")
        client.responder = { null }
        QueueSyncUpTask.afterQueueRead = {
            QueueSyncUpTask.afterQueueRead = null
            manager.retryParkedEntries(manager.listParkedEntries().map { it.getLong(SyncQueue.SEQUENCE) })
        }
        try {
            val first = runQueueSync()

            assertEquals(SyncState.Status.DONE, first.status)
            assertEquals(emptyList<String>(), client.requestLines())
            assertEquals(listOf("PENDING", "PENDING", "PENDING"), statuses())
        } finally {
            QueueSyncUpTask.afterQueueRead = null
        }

        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("PATCH Account/001R", "POST Contact", "POST Account"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    private fun retryAllParked() = manager.retryParkedEntries(manager.listParkedEntries().map { it.getLong(SyncQueue.SEQUENCE) })

    @Test
    fun test_givenResolvedUpsertDestination_whenUpsertRetriedDuringUnrelatedRequest_thenUpdateOfDestinationWaitsAndIsSentAfter() {
        insertCleanRecord(CONTACTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        manager.createLocal(ACCOUNTS, account("local_n").put("Name", "older").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "other"))
        manager.updateLocal(CONTACTS, "001A", JSONObject().put("Name", "newer"))
        var rejectOnce = true
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(200, """{"Id":"001A"}""")
                it.path.endsWith("ExtId__c/ext-1") && rejectOnce -> { rejectOnce = false; Reply(400, REJECTED) }
                else -> null
            }
        }
        // The upsert is rejected and resolved to 001A; the app retries it while the unrelated 001B goes out
        client.onRequest = { request ->
            if (request.path.endsWith("001B")) {
                client.onRequest = null
                retryAllParked()
            }
        }

        val first = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(listOf("PATCH Account/ExtId__c/ext-1", "PATCH Account/001B"), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(listOf("PENDING", "PENDING"), statuses())

        client.requests.clear()
        val second = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("PATCH Account/ExtId__c/ext-1", "PATCH Account/001A"), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenBlockerRetriedDuringUnrelatedRequest_whenThatRequestRejected_thenPendingDependantOfBlockerNotParked() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001W")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "a"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // A parked
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "u"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "b"))
        client.requests.clear()
        client.responder = { if (it.path.endsWith("001W")) Reply(400, REJECTED) else null }
        client.onRequest = { request ->
            if (request.path.endsWith("001W")) {
                client.onRequest = null
                retryAllParked()
            }
        }

        val first = runQueueSync()

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(listOf("PATCH Account/001W"), client.requestLines())
        assertEquals(listOf("PENDING", "PARKED", "PENDING"), statuses())

        client.requests.clear()
        client.responder = { null }
        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001R"), client.requestLines())
        assertEquals(listOf("a", "b"), client.requests.map { it.getRequestBodyAsJson().getString("Name") })
    }

    @Test
    fun test_givenBlockerParkedDuringRun_whenRetriedDuringUnrelatedRequest_thenLaterEditNotParkedAndSentInOrder() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001W")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "a"))
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "u"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "b"))
        client.responder = { if (it.path.endsWith("001R")) Reply(400, REJECTED) else null }
        client.onRequest = { request ->
            if (request.path.endsWith("001W")) {
                client.onRequest = null
                retryAllParked() // A was parked by this very run
            }
        }

        val first = runQueueSync()

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001W"), client.requestLines())
        assertEquals(listOf("PENDING", "PENDING"), statuses())

        client.requests.clear()
        client.responder = { null }
        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("a", "b"), client.requests.map { it.getRequestBodyAsJson().getString("Name") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenDeferredUpsertWhoseBlockerIsRetriedDuringItsDestinationLookup_thenUpsertNotParkedAndSentAfterBlocker() {
        insertCleanRecord(ACCOUNTS, "001X")
        manager.updateLocal(ACCOUNTS, "001X", JSONObject().put("Name", "a"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // A parked
        manager.createLocal(ACCOUNTS, account("local_b").put("ExtId__c", "ext-2")) // B: lands on 001X, behind A
        client.requests.clear()
        client.responder = { if (it.method == RestRequest.RestMethod.GET) Reply(200, """{"Id":"001X"}""") else null }
        client.onRequest = { request ->
            if (request.method == RestRequest.RestMethod.GET) {
                client.onRequest = null
                retryAllParked()
            }
        }

        val first = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(listOf("PENDING", "PENDING"), statuses())

        client.requests.clear()
        val second = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("PATCH Account/001X", "PATCH Account/ExtId__c/ext-2"), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenChainOfDependants_whenBlockerRetriedAndUnrelatedRequestRejected_thenWholeChainStaysPending() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001W")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "a"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // A parked
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "u"))
        manager.createLocal(CONTACTS, contact("local_b").put("AccountId", "001R")) // B refers to A
        manager.createLocal(ACCOUNTS, account("local_c").put("Description", "local_b")) // C refers to B
        client.requests.clear()
        client.responder = { if (it.path.endsWith("001W")) Reply(400, REJECTED) else null }
        client.onRequest = { request ->
            if (request.path.endsWith("001W")) {
                client.onRequest = null
                retryAllParked()
            }
        }

        val first = runQueueSync()

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(listOf("PATCH Account/001W"), client.requestLines())
        assertEquals(listOf("PENDING", "PARKED", "PENDING", "PENDING"), statuses())

        client.requests.clear()
        client.nextIds.add("003B")
        client.nextIds.add("001C")
        client.responder = { null }
        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("PATCH Account/001R", "POST Contact", "POST Account"), client.requestLines())
    }

    @Test
    fun test_givenBlockerRetriedBetweenParkDecisionAndParkWrite_thenDependantNotParkedAndSentAfterBlocker() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "a"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // A parked
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "b")) // B behind A
        client.requests.clear()
        client.responder = { null }
        QueueSyncUpTask.beforeParkWrite = {
            QueueSyncUpTask.beforeParkWrite = null
            retryAllParked()
        }
        try {
            val first = runQueueSync()

            assertEquals(SyncState.Status.DONE, first.status)
            assertEquals(emptyList<String>(), client.requestLines())
            assertEquals(listOf("PENDING", "PENDING"), statuses())
        } finally {
            QueueSyncUpTask.beforeParkWrite = null
        }

        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("a", "b"), client.requests.map { it.getRequestBodyAsJson().getString("Name") })
    }

    @Test
    fun test_givenBlockerRetriedBeforeParkWriteAndOtherBlockerParked_thenNoRequestInsideTransactionAndUpsertStaysPending() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001C")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "a"))
        manager.updateLocal(ACCOUNTS, "001C", JSONObject().put("Name", "c"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // A (001R) and C (001C) parked
        val retryA = manager.listParkedEntries().first { it.getString(SyncQueue.RECORD_ID) == "001R" }.getLong(SyncQueue.SEQUENCE)
        // The last entry is an upsert that refers to A: deferred without any lookup
        manager.createLocal(ACCOUNTS, account("local_b").put("ExtId__c", "ext-2").put("Description", "001R"))
        client.requests.clear()
        val requestsInTransaction = mutableListOf<String>()
        client.responder = { Reply(404, """[{"errorCode":"NOT_FOUND","message":"none"}]""") }
        client.onRequest = { request ->
            if (store.database.inTransaction()) requestsInTransaction.add(request.path)
        }
        QueueSyncUpTask.beforeParkWrite = {
            QueueSyncUpTask.beforeParkWrite = null
            manager.retryParkedEntries(listOf(retryA))
        }
        try {
            runQueueSync(QueueSyncUpTarget("ExtId__c"))
        } finally {
            QueueSyncUpTask.beforeParkWrite = null
            client.onRequest = null
        }

        assertEquals(emptyList<String>(), requestsInTransaction)
        assertEquals(listOf("PENDING", "PARKED", "PENDING"), statuses())
    }

    @Test
    fun test_givenBlockerAndUpsertDependantDiscardedBeforeParkWriteAndOtherBlockerParked_thenNoLookupAndSyncDone() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001C")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "a"))
        manager.updateLocal(ACCOUNTS, "001C", JSONObject().put("Name", "c"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // A (001R) and C (001C) parked
        manager.createLocal(ACCOUNTS, account("local_b").put("ExtId__c", "ext-2").put("Description", "001R"))
        client.requests.clear()
        client.responder = { Reply(500, """[{"errorCode":"SERVER_ERROR","message":"down"}]""") }
        QueueSyncUpTask.beforeParkWrite = {
            QueueSyncUpTask.beforeParkWrite = null
            // The app discards A together with its dependant B (both in the closure)
            manager.discardParkedEntries(listOf(manager.listParkedEntries().first { it.getString(SyncQueue.RECORD_ID) == "001R" }.getLong(SyncQueue.SEQUENCE)))
        }
        try {
            val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

            assertEquals(SyncState.Status.DONE, sync.status)
        } finally {
            QueueSyncUpTask.beforeParkWrite = null
        }

        assertEquals(emptyList<String>(), client.requestLines())
        assertEquals(listOf("PARKED"), statuses())
    }

    @Test
    fun test_givenParkedUpsertDiscardedDuringStartupLookup_whenLookupTransportError_thenSyncDoneAndLaterUpdateSent() {
        insertCleanRecord(ACCOUNTS, "001W")
        manager.createLocal(ACCOUNTS, account("local_p").put("ExtId__c", "ext-p"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // the upsert is parked
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "u")) // unrelated edit, queued after it
        client.requests.clear()
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) {
                // The app discards the parked upsert while its destination is being looked up
                manager.discardParkedEntries(manager.listParkedEntries().map { e -> e.getLong(SyncQueue.SEQUENCE) })
                Reply(500, """[{"errorCode":"SERVER_ERROR","message":"down"}]""")
            } else null
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001W"), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenParkedUpsertDiscardedDuringStartupLookup_whenLookupInconclusive_thenUnrelatedUpdateOfSameTypeSent() {
        insertCleanRecord(ACCOUNTS, "001W")
        manager.createLocal(ACCOUNTS, account("local_p").put("ExtId__c", "ext-p"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // the upsert is parked
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "u")) // unrelated edit, queued after it
        client.requests.clear()
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) {
                // The app discards the parked upsert while its destination is being looked up
                manager.discardParkedEntries(manager.listParkedEntries().map { e -> e.getLong(SyncQueue.SEQUENCE) })
                Reply(403, """[{"errorCode":"INSUFFICIENT_ACCESS","message":"no"}]""")
            } else null
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001W"), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenParkedUpsertDiscardedDuringStaleDestinationRefresh_thenSyncDoneAndLaterUpdateSent() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001W")
        insertCleanRecord(ACCOUNTS, "001X")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r")) // R, rejected: parks what depends on it
        for (name in listOf("a", "b", "c")) { // three upserts with different external ids, parked as dependants of R
            manager.createLocal(ACCOUNTS, account("local_$name").put("ExtId__c", "ext-$name").put("Description", "001R"))
        }
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "u1")) // unrelated: its success makes the destinations stale
        manager.updateLocal(ACCOUNTS, "001X", JSONObject().put("Name", "u2")) // the refresh before this one finds A gone
        var updated = false
        var discarded = false
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) {
                if (updated && !discarded) {
                    discarded = true
                    // The app discards a parked upsert while the destinations are refreshed
                    val a = manager.listParkedEntries().first { e -> e.getString(SyncQueue.RECORD_ID) == "local_a" }
                    manager.discardParkedEntries(listOf(a.getLong(SyncQueue.SEQUENCE)))
                }
                Reply(404, """[{"errorCode":"NOT_FOUND","message":"none"}]""")
            } else if (it.path.endsWith("001R")) {
                Reply(400, REJECTED)
            } else {
                if (it.path.endsWith("001W")) updated = true
                null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(discarded)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001W", "PATCH Account/001X"), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(listOf("001R", "local_b", "local_c"), queueEntries().let { q -> (0 until q.length()).map { i -> q.getJSONObject(i).getString(SyncQueue.RECORD_ID) } })
    }

    @Test
    fun test_givenBlockersAndPendingDependantDiscardedDuringStartupLookup_thenDependantNotSent() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "ext-a")) // A (upsert)
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r")) // R
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // R and A parked
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "b")) // B depends on R
        client.requests.clear()
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) {
                // While A's destination is looked up, the app discards A and R (and so B)
                manager.discardParkedEntries(manager.listParkedEntries().map { e -> e.getLong(SyncQueue.SEQUENCE) })
                Reply(404, """[{"errorCode":"NOT_FOUND","message":"none"}]""")
            } else null
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(emptyList<String>(), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenParkedUpsertDiscardedDuringStartupLookup_whenLaterUpsertSameExternalId_thenSentWithoutExtraLookup() {
        insertCleanRecord(ACCOUNTS, "001W")
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "ext-x"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // A parked
        manager.createLocal(ACCOUNTS, account("local_b").put("ExtId__c", "ext-x")) // B, same external id
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "u")) // something follows B
        client.requests.clear()
        var lookups = 0
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) {
                lookups++
                if (lookups == 1) {
                    manager.discardParkedEntries(manager.listParkedEntries().map { e -> e.getLong(SyncQueue.SEQUENCE) })
                    Reply(404, """[{"errorCode":"NOT_FOUND","message":"none"}]""")
                } else Reply(500, """[{"errorCode":"SERVER_ERROR","message":"down"}]""")
            } else null
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, lookups)
        assertEquals(listOf("PATCH Account/ExtId__c/ext-x", "PATCH Account/001W"), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenRootAndRetriedDependantUpsertDiscardedTogetherDuringLookup_thenUnrelatedUpsertSentWithoutExtraLookup() {
        insertCleanRecord(ACCOUNTS, "001R")
        insertCleanRecord(ACCOUNTS, "001W")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r")) // R
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "ext-a").put("Description", "001R")) // A depends on R
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // R parked, A parked with it
        val retryA = manager.listParkedEntries().first { it.getString(SyncQueue.RECORD_ID) == "local_a" }.getLong(SyncQueue.SEQUENCE)
        val rootR = manager.listParkedEntries().first { it.getString(SyncQueue.RECORD_ID) == "001R" }.getLong(SyncQueue.SEQUENCE)
        manager.retryParkedEntries(listOf(retryA)) // A pending again, R still parked
        manager.createLocal(ACCOUNTS, account("local_b").put("ExtId__c", "ext-b")) // B, unrelated
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "u")) // something follows B
        client.requests.clear()
        var lookups = 0
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) {
                lookups++
                if (lookups == 1) {
                    manager.discardParkedEntries(listOf(rootR)) // removes A with it
                    Reply(404, """[{"errorCode":"NOT_FOUND","message":"none"}]""")
                } else Reply(503, """[{"errorCode":"SERVICE_UNAVAILABLE","message":"down"}]""")
            } else null
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, lookups)
        assertEquals(listOf("PATCH Account/ExtId__c/ext-b", "PATCH Account/001W"), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenOtherBlockerRetriedWhileDiscardedBlockerIsDropped_thenNewerUpdateOfItsRecordWaits() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b")) // B
        manager.createLocal(ACCOUNTS, account("local_x").put("ExtId__c", "ext-x")) // X (upsert)
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // B and X parked
        val seqB = manager.listParkedEntries().first { it.getString(SyncQueue.RECORD_ID) == "001B" }.getLong(SyncQueue.SEQUENCE)
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "n")) // N, newer edit of B's record
        client.requests.clear()
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) {
                manager.discardParkedEntries(manager.listParkedEntries().filter { e -> e.getString(SyncQueue.RECORD_ID) == "local_x" }.map { e -> e.getLong(SyncQueue.SEQUENCE) })
                // The app retries B while the replay checks which of its blockers still exist
                SyncQueue.afterPageRead = {
                    SyncQueue.afterPageRead = null
                    manager.retryParkedEntries(listOf(seqB))
                }
                Reply(404, """[{"errorCode":"NOT_FOUND","message":"none"}]""")
            } else null
        }
        try {
            val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

            assertEquals(SyncState.Status.DONE, sync.status)
        } finally {
            SyncQueue.afterPageRead = null
        }

        assertEquals(emptyList<String>(), client.requestLines().filter { !it.startsWith("GET") })
        assertEquals(listOf("PENDING", "PENDING"), statuses())
    }

    @Test
    fun test_givenEntryAppendedBetweenPages_whenSnapshotRead_thenNotInSnapshot() {
        insertCleanRecord(ACCOUNTS, "001R")
        for (i in 1..4) manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "n$i"))
        val oldPageSize = SyncQueue.queryPageSize
        SyncQueue.queryPageSize = 2
        var appended = false
        SyncQueue.afterPageRead = {
            if (!appended) {
                appended = true
                manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "late"))
            }
        }
        try {
            val (pending, _) = SyncQueue.snapshot(store)

            assertEquals(4, pending.size)
        } finally {
            SyncQueue.queryPageSize = oldPageSize
            SyncQueue.afterPageRead = null
        }
        assertEquals(5, queueEntries().length())
    }

    @Test
    fun test_givenStaleSequenceOfDrainedEntry_whenNewEntryParked_thenRetryAndDiscardRejectedAndNewEntryUntouched() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "first"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        val staleSequence = manager.listParkedEntries().single().getLong(SyncQueue.SEQUENCE)
        manager.discardParkedEntries(listOf(staleSequence)) // the queue drains
        assertEquals(0, queueEntries().length())
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "second"))
        runQueueSync()
        val newSequence = manager.listParkedEntries().single().getLong(SyncQueue.SEQUENCE)

        assertTrue(newSequence > staleSequence)
        try {
            manager.retryParkedEntries(listOf(staleSequence))
            fail("expected MobileSyncException")
        } catch (e: SyncManager.MobileSyncException) {
            // expected
        }
        try {
            manager.discardParkedEntries(listOf(staleSequence))
            fail("expected MobileSyncException")
        } catch (e: SyncManager.MobileSyncException) {
            // expected
        }
        assertEquals(listOf("PARKED"), statuses())
        assertEquals(newSequence, manager.listParkedEntries().single().getLong(SyncQueue.SEQUENCE))
    }

    @Test
    fun test_givenEntryRemovedAtPageBoundary_whenQueueRead_thenNoEntrySkipped() {
        insertCleanRecord(ACCOUNTS, "001R")
        for (i in 1..5) manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "n$i"))
        val all = queueEntries()
        val firstEntryId = all.getJSONObject(0).getLong(com.salesforce.androidsdk.smartstore.store.SmartStore.SOUP_ENTRY_ID)
        val oldPageSize = SyncQueue.queryPageSize
        SyncQueue.queryPageSize = 2
        var removed = false
        SyncQueue.afterPageRead = {
            if (!removed) { // after the first page: an earlier row disappears (the app discards or a sync down drops it)
                removed = true
                store.delete(SyncQueue.QUEUE_SOUP, firstEntryId)
            }
        }
        try {
            val (pending, _) = SyncQueue.snapshot(store)

            // Every entry present when the read started is returned (an offset-based second page would skip entry 3)
            assertEquals((0 until all.length()).map { all.getJSONObject(it).getLong(com.salesforce.androidsdk.smartstore.store.SmartStore.SOUP_ENTRY_ID) }, pending)
        } finally {
            SyncQueue.queryPageSize = oldPageSize
            SyncQueue.afterPageRead = null
        }
    }

    // endregion

    // region discardParkedEntries (criteria 22, 23, 24, 25, 26)

    @Test
    fun test_givenParkedCreateRoot_whenDiscard_thenClosureRemovedAndLocalRecordDeleted() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.updateLocal(ACCOUNTS, "local_p", JSONObject().put("Phone", "p"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_p"))
        insertCleanRecord(ACCOUNTS, "001X")
        manager.updateLocal(ACCOUNTS, "001X", JSONObject().put("Name", "x1"))
        client.responder = { if (it.path.endsWith("Account")) Reply(400, REJECTED) else null }
        runQueueSync()
        assertEquals(3, manager.listParkedEntries().size)

        manager.discardParkedEntries(listOf(manager.listParkedEntries()[0].getLong(SyncQueue.SEQUENCE)))

        assertEquals(0, queueEntries().length()) // the entry of 001X was sent by the run
        assertNull(findRecord(ACCOUNTS, "local_p"))
        assertNull(findRecord(CONTACTS, "local_c"))
        assertNotNull(findRecord(ACCOUNTS, "001X"))
    }

    @Test
    fun test_givenParkedUpdate_whenDiscard_thenFlagsAndLastErrorClearedValuesKept() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "edited"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        assertNotNull(findRecord(ACCOUNTS, "001R")!!.opt(SyncTarget.LAST_ERROR))

        manager.discardParkedEntries(listOf(manager.listParkedEntries()[0].getLong(SyncQueue.SEQUENCE)))

        assertEquals(0, queueEntries().length())
        val record = findRecord(ACCOUNTS, "001R")!!
        assertEquals("edited", record.getString("Name"))
        assertFalse(record.getBoolean(SyncTarget.LOCAL))
        assertFalse(record.getBoolean(SyncTarget.LOCALLY_UPDATED))
        assertFalse(record.has(SyncTarget.LAST_ERROR) && !record.isNull(SyncTarget.LAST_ERROR))
    }

    @Test
    fun test_givenParkedDelete_whenDiscard_thenRecordNoLongerFlaggedDeleted() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.deleteLocal(ACCOUNTS, "001R")
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()

        manager.discardParkedEntries(listOf(manager.listParkedEntries()[0].getLong(SyncQueue.SEQUENCE)))

        val record = findRecord(ACCOUNTS, "001R")!!
        assertFalse(record.getBoolean(SyncTarget.LOCALLY_DELETED))
        assertFalse(record.getBoolean(SyncTarget.LOCAL))
    }

    @Test
    fun test_givenOtherEntryRemainsForRecord_whenDiscard_thenFlagsStay() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "r2"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        // Only the second entry is discarded (a dependant): the first remains for the record
        manager.discardParkedEntries(listOf(manager.listParkedEntries()[1].getLong(SyncQueue.SEQUENCE)))

        assertEquals(1, queueEntries().length())
        val record = findRecord(ACCOUNTS, "001R")!!
        assertTrue(record.getBoolean(SyncTarget.LOCAL))
        assertTrue(record.getBoolean(SyncTarget.LOCALLY_UPDATED))
    }

    @Test
    fun test_givenInvalidSequence_whenDiscard_thenErrorAndNothingChanged() {
        insertCleanRecord(ACCOUNTS, "001R")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        val before = queueEntries().toString()
        val recordBefore = findRecord(ACCOUNTS, "001R").toString()
        val sequence = manager.listParkedEntries()[0].getLong(SyncQueue.SEQUENCE)

        try {
            manager.discardParkedEntries(listOf(sequence, 999L))
            fail("expected MobileSyncException")
        } catch (e: SyncManager.MobileSyncException) {
            // expected
        }

        assertEquals(before, queueEntries().toString())
        assertEquals(recordBefore, findRecord(ACCOUNTS, "001R").toString())
    }

    // endregion

    // region Helpers

    private fun statuses(): List<String> = queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getString(SyncQueue.STATUS) } }

    private fun runQueueSync(target: QueueSyncUpTarget = QueueSyncUpTarget()): SyncState {
        val sync = manager.createSyncUp(target as SyncUpTarget, SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        while (true) {
            val state = callbacks.getNextSyncUpdate(sync.id)
            if (state.status != SyncState.Status.RUNNING && state.status != SyncState.Status.NEW) return state
        }
    }

    private fun findRecord(soupName: String, id: String): JSONObject? {
        val rows = store.query(QuerySpec.buildExactQuerySpec(soupName, "Id", id, null, null, 10), 0)
        return rows.optJSONObject(0)
    }

    private fun queueEntries(): JSONArray = store.query(
        QuerySpec.buildAllQuerySpec(SyncQueue.QUEUE_SOUP, SyncQueue.SEQUENCE, QuerySpec.Order.ascending, 100),
        0
    )

    private fun insertCleanRecord(soup: String, id: String) {
        val record = JSONObject()
            .put("Id", id)
            .put("Name", "name-$id")
            .put("attributes", JSONObject().put("type", "Account"))
            .put(SyncTarget.LOCAL, false)
            .put(SyncTarget.LOCALLY_CREATED, false)
            .put(SyncTarget.LOCALLY_UPDATED, false)
            .put(SyncTarget.LOCALLY_DELETED, false)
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
        private const val DB_NAME = "queueInspectionTestDb"
        private const val ACCOUNTS = "accounts"
        private const val CONTACTS = "contacts"
        private const val REJECTED = """[{"errorCode":"INVALID_FIELD","message":"bad value"}]"""
    }

    // endregion
}
