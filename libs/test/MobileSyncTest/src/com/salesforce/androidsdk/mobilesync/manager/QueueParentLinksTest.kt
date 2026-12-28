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
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.target.SyncUpTarget
import com.salesforce.androidsdk.mobilesync.util.LocalParent
import com.salesforce.androidsdk.mobilesync.util.SyncOptions
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.mobilesync.util.SyncUpdateCallbackQueue
import com.salesforce.androidsdk.rest.RestRequest.RestMethod
import com.salesforce.androidsdk.smartstore.store.IndexSpec
import com.salesforce.androidsdk.smartstore.store.QuerySpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tests of the replay, the transitive parking and the cascade delete of trees of records linked with createLocal(parent).
 * Network-free: requests go to a fake rest client, records live in a global store.
 */
@RunWith(AndroidJUnit4::class)
class QueueParentLinksTest {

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

    // region Replay (criteria 9, 10, 11)

    /** parent (accounts) <- child (contacts, AccountId) <- grandchild (accounts, ContactId) */
    private fun createTree(parentId: String = "local_p", childId: String = "local_c", grandchildId: String = "local_g") {
        manager.createLocal(ACCOUNTS, account(parentId))
        manager.createLocal(CONTACTS, contact(childId), LocalParent(ACCOUNTS, parentId, "AccountId"))
        manager.createLocal(ACCOUNTS, account(grandchildId), LocalParent(CONTACTS, childId, "ContactId"))
    }

    @Test
    fun test_givenNewParentChildAndGrandchild_whenSyncUp_thenReplayedInOrderWithRemappedReferences() {
        createTree()
        client.nextIds.addAll(listOf("001ABCDEFGHIJKL", "003ABCDEFGHIJKLMNO", "001GRANDCHILD123"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "POST Contact", "POST Account"), client.requestLines())
        assertEquals("001ABCDEFGHIJKL", client.requests[1].getRequestBodyAsJson().getString("AccountId"))
        assertEquals("003ABCDEFGHIJKLMNO", client.requests[2].getRequestBodyAsJson().getString("ContactId"))
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_p"))
        assertEquals("001ABCDEFGHIJKL", findRecord(CONTACTS, "003ABCDEFGHIJKLMNO")!!.getString("AccountId"))
        assertEquals("003ABCDEFGHIJKLMNO", findRecord(ACCOUNTS, "001GRANDCHILD123")!!.getString("ContactId"))
    }

    @Test
    fun test_givenQueuedTreeBeforeFirstReplay_whenParentCreateReplayed_thenStoredEntriesAreRemappedBeforeEachDescendantIsSent() {
        createTree()
        client.nextIds.addAll(listOf("001P", "003C", "001G"))
        fun createEntry(recordId: String) = entryList().first { it.getString(SyncQueue.RECORD_ID) == recordId && it.getString(SyncQueue.KIND) == "CREATE" }
        fun check(recordId: String, soup: String, field: String, serverId: String) {
            val entry = createEntry(recordId)
            assertEquals(serverId, entry.getString(SyncQueue.PARENT_REF))
            assertEquals(serverId, entry.getJSONObject(SyncQueue.CHANGES).getString(field))
            assertEquals(serverId, findRecord(soup, recordId)!!.getString(field))
        }
        var checked = 0
        client.onRequest = {
            when (client.requests.size) {
                2 -> { check("local_c", CONTACTS, "AccountId", "001P"); checked++ }
                3 -> { check("local_g", ACCOUNTS, "ContactId", "003C"); checked++ }
            }
        }

        assertEquals(SyncState.Status.DONE, runQueueSync().status)
        assertEquals(3, client.requests.size)
        assertEquals(2, checked)
    }

    @Test
    fun test_givenServerParentUpdatedChildCreatedAndUpdated_whenSyncUp_thenReplayedInSequenceOrder() {
        insertCleanRecord(ACCOUNTS, "001S", "Account")
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Phone", "1"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "001S", "AccountId"))
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Phone", "2")) // after the child CREATE
        manager.createLocal(ACCOUNTS, account("local_g"), LocalParent(CONTACTS, "local_c", "ContactId"))
        manager.updateLocal(CONTACTS, "local_c", JSONObject().put("LastName", "later"))
        client.nextIds.addAll(listOf("003C", "001G"))

        assertEquals(SyncState.Status.DONE, runQueueSync().status)

        assertEquals(listOf("PATCH Account/001S", "POST Contact", "PATCH Account/001S", "POST Account", "PATCH Contact/003C"), client.requestLines())
        assertEquals("001S", client.requests[1].getRequestBodyAsJson().getString("AccountId"))
        assertEquals("2", client.requests[2].getRequestBodyAsJson().getString("Phone"))
        assertEquals("003C", client.requests[3].getRequestBodyAsJson().getString("ContactId"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenNewParentUpdatedOtherChildAndGrandchild_whenSyncUp_thenReplayedInSequenceOrder() {
        insertCleanRecord(CONTACTS, "003E", "Contact", mapOf("AccountId" to "001OTHER"))
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.updateLocal(CONTACTS, "003E", JSONObject().put("LastName", "x"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_p", "AccountId"))
        manager.createLocal(ACCOUNTS, account("local_g"), LocalParent(CONTACTS, "local_c", "ContactId"))
        client.nextIds.addAll(listOf("001P", "003C", "001G"))

        assertEquals(SyncState.Status.DONE, runQueueSync().status)

        assertEquals(listOf("POST Account", "PATCH Contact/003E", "POST Contact", "POST Account"), client.requestLines())
        assertEquals("001P", client.requests[2].getRequestBodyAsJson().getString("AccountId"))
        assertEquals("003C", client.requests[3].getRequestBodyAsJson().getString("ContactId"))
    }

    // endregion

    // region Transitive parking (criteria 12-17)

    @Test
    fun test_givenParentCreateRejected_whenSyncUp_thenWholeTreeParkedAndUnrelatedSent() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        createTree()
        manager.updateLocal(CONTACTS, "local_c", JSONObject().put("LastName", "later"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Phone", "9"))
        client.responder = { if (it.method == RestMethod.POST) Reply(400, REJECTED) else null }

        assertEquals(SyncState.Status.DONE, runQueueSync().status)

        assertEquals(listOf("POST Account", "PATCH Account/001U"), client.requestLines())
        val entries = entryList()
        assertEquals(4, entries.size) // the unrelated update was sent and removed
        assertTrue(entries.all { it.getString(SyncQueue.STATUS) == "PARKED" })
        assertTrue(!entries[0].isNull(SyncQueue.LAST_ERROR) && entries[0].has(SyncQueue.LAST_ERROR))
    }

    @Test
    fun test_givenChildCreateRejected_whenSyncUp_thenGrandchildParkedAndParentSent() {
        createTree()
        client.nextIds.add("001P")
        client.responder = { if (it.method == RestMethod.POST && it.path.endsWith("Contact")) Reply(400, REJECTED) else null }

        assertEquals(SyncState.Status.DONE, runQueueSync().status)

        assertEquals(listOf("POST Account", "POST Contact"), client.requestLines())
        val entries = entryList()
        assertEquals(listOf("local_c", "local_g"), entries.map { it.getString(SyncQueue.RECORD_ID) })
        assertEquals(listOf("PARKED", "PARKED"), entries.map { it.getString(SyncQueue.STATUS) })
        assertNotNull(findRecord(ACCOUNTS, "001P"))
    }

    @Test
    fun test_givenServerParentUpdateRejected_whenSyncUp_thenChildrenAndDescendantsParked() {
        insertCleanRecord(ACCOUNTS, "001S", "Account")
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Phone", "1"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "001S", "AccountId"))
        manager.createLocal(ACCOUNTS, account("local_g"), LocalParent(CONTACTS, "local_c", "ContactId"))
        client.responder = { if (it.method == RestMethod.PATCH) Reply(400, REJECTED) else null }

        assertEquals(SyncState.Status.DONE, runQueueSync().status)

        assertEquals(listOf("PATCH Account/001S"), client.requestLines())
        assertEquals(listOf("PARKED", "PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenTreeParkedInEarlierRun_whenSyncUpAgain_thenDescendantsStillHeldBack() {
        createTree()
        client.responder = { if (it.method == RestMethod.POST) Reply(400, REJECTED) else null }
        runQueueSync()
        client.requests.clear()
        client.responder = null
        // A descendant written after the first run, while its parent is already parked
        manager.createLocal(CONTACTS, contact("local_c2"), LocalParent(ACCOUNTS, "local_p", "AccountId"))
        assertEquals(listOf("PARKED", "PARKED", "PARKED", "PENDING"), statuses())

        assertEquals(SyncState.Status.DONE, runQueueSync().status)

        assertEquals(0, client.requests.size)
        assertEquals(listOf("PARKED", "PARKED", "PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenDependantReferencingParentOnlyThroughParentRef_whenParentParked_thenDependantParked() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_p", "AccountId"))
        // The CREATE changes no longer hold the parent id: parentRef is the only link left
        val entry = entryList().first { it.getString(SyncQueue.RECORD_ID) == "local_c" }
        entry.getJSONObject(SyncQueue.CHANGES).remove("AccountId")
        store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
        client.responder = { if (it.method == RestMethod.POST) Reply(400, REJECTED) else null }

        assertEquals(SyncState.Status.DONE, runQueueSync().status)

        assertEquals(listOf("POST Account"), client.requestLines())
        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    /** Removes the lookup values from the stored CREATE payloads and the rows: parentRef is then the only link */
    private fun stripLookups() {
        for (entry in entryList()) {
            if (entry.optString(SyncQueue.PARENT_REF).isEmpty()) continue
            val field = if (entry.getString(SyncQueue.SOUP_NAME) == CONTACTS) "AccountId" else "ContactId"
            entry.getJSONObject(SyncQueue.CHANGES).remove(field)
            store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
            val row = findRecord(entry.getString(SyncQueue.SOUP_NAME), entry.getString(SyncQueue.RECORD_ID))!!
            row.remove(field)
            store.update(entry.getString(SyncQueue.SOUP_NAME), row, row.getLong(SmartStore.SOUP_ENTRY_ID))
        }
    }

    @Test
    fun test_givenParkedTree_whenRetryRoot_thenWholeTreeIsPendingAndReplayedInOrder() {
        createTree()
        stripLookups()
        client.responder = { if (it.method == RestMethod.POST) Reply(400, REJECTED) else null }
        runQueueSync()
        client.requests.clear()
        client.responder = null
        client.nextIds.addAll(listOf("001P", "003C", "001G"))
        assertEquals(listOf("PARKED", "PARKED", "PARKED"), statuses())

        manager.retryParkedEntries(listOf(entryList()[0].getLong(SyncQueue.SEQUENCE)))

        assertEquals(listOf("PENDING", "PENDING", "PENDING"), statuses())
        assertEquals(SyncState.Status.DONE, runQueueSync().status)
        assertEquals(listOf("POST Account", "POST Contact", "POST Account"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenParkedTree_whenDiscardRoot_thenTreeAndItsRowsAreRemoved() {
        createTree()
        stripLookups()
        client.responder = { if (it.method == RestMethod.POST) Reply(400, REJECTED) else null }
        runQueueSync()

        manager.discardParkedEntries(listOf(entryList()[0].getLong(SyncQueue.SEQUENCE)))

        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_p"))
        assertNull(findRecord(CONTACTS, "local_c"))
        assertNull(findRecord(ACCOUNTS, "local_g"))
    }

    @Test
    fun test_givenParkedServerRootWithChildren_whenDiscardRoot_thenRootRowSurvivesCleanAndChildrenGone() {
        insertCleanRecord(ACCOUNTS, "001S", "Account")
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Phone", "1"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "001S", "AccountId"))
        manager.createLocal(ACCOUNTS, account("local_g"), LocalParent(CONTACTS, "local_c", "ContactId"))
        stripLookups()
        client.responder = { if (it.method == RestMethod.PATCH) Reply(400, REJECTED) else null }
        runQueueSync()
        assertEquals(listOf("PARKED", "PARKED", "PARKED"), statuses())

        manager.discardParkedEntries(listOf(entryList()[0].getLong(SyncQueue.SEQUENCE)))

        assertEquals(0, queueEntries().length())
        val root = findRecord(ACCOUNTS, "001S")!!
        assertEquals(false, root.getBoolean(SyncTarget.LOCAL))
        assertEquals(false, root.getBoolean(SyncTarget.LOCALLY_UPDATED))
        assertNull(findRecord(CONTACTS, "local_c"))
        assertNull(findRecord(ACCOUNTS, "local_g"))
    }

    // endregion

    // region Cascade delete with a sync up (criteria 18, 19, 22)

    @Test
    fun test_givenParkedTreeWithUpdates_whenDeleteRoot_thenEverythingGoneAndNothingSent() {
        createTree()
        manager.updateLocal(CONTACTS, "local_c", JSONObject().put("LastName", "later"))
        client.responder = { if (it.method == RestMethod.POST) Reply(400, REJECTED) else null }
        runQueueSync()
        client.requests.clear()
        client.responder = null

        val returned = manager.deleteLocal(ACCOUNTS, "local_p")

        assertEquals("local_p", returned.getString("Id"))
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_p"))
        assertNull(findRecord(CONTACTS, "local_c"))
        assertNull(findRecord(ACCOUNTS, "local_g"))
        assertEquals(SyncState.Status.DONE, runQueueSync().status)
        assertEquals(0, client.requests.size)
    }

    @Test
    fun test_givenRejectedOrParkedCreateWithoutDescendants_whenDeleteLocal_thenRemovedAndNothingSent() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        assertEquals(listOf("PARKED"), statuses())
        client.requests.clear()
        client.responder = null

        manager.deleteLocal(ACCOUNTS, "local_1")

        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_1"))
        assertEquals(SyncState.Status.DONE, runQueueSync().status)
        assertEquals(0, client.requests.size)
    }

    @Test
    fun test_givenUnsentRecordWithoutDescendants_whenDeleteLocalThenSyncUp_thenNoRequest() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Phone", "1"))

        manager.deleteLocal(ACCOUNTS, "local_1")

        assertEquals(0, queueEntries().length())
        assertEquals(SyncState.Status.DONE, runQueueSync().status)
        assertEquals(0, client.requests.size)
    }

    @Test
    fun test_givenAcceptedUnresolvedParentFromRealReplay_whenDeleteLocal_thenOldBehaviorDeleteQueued() {
        manager.createLocal(ACCOUNTS, account("local_p").put("ExtId__c", "ext-1"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_p", "AccountId"))
        client.responder = { if (it.method == RestMethod.PATCH) Reply(204, "") else Reply(404, "not found") }
        assertEquals(SyncState.Status.FAILED, runQueueSync(QueueSyncUpTarget("ExtId__c")).status)
        val parentEntry = entryList().first { it.getString(SyncQueue.RECORD_ID) == "local_p" }
        assertTrue(parentEntry.optBoolean(SyncQueue.ACCEPTED_UNRESOLVED, false))

        manager.deleteLocal(ACCOUNTS, "local_p")

        assertNotNull(findRecord(CONTACTS, "local_c"))
        assertEquals("DELETE", entryList().last().getString(SyncQueue.KIND))
        assertEquals(true, findRecord(ACCOUNTS, "local_p")!!.getBoolean(SyncTarget.LOCALLY_DELETED))
    }

    // endregion

    // region In-flight CREATE (deleteLocal while the request is out)

    @Test
    fun test_givenCreateInFlight_whenDeleteLocalBeforeAnswer_thenDeleteQueuedRemappedAndSentAfterCreate() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        client.nextIds.add("001SERVER")
        var deletedEntries = -1
        var flagged = false
        client.onRequest = {
            if (client.requests.size == 1) {
                manager.deleteLocal(ACCOUNTS, "local_1")
                // Before the answer: the row is flagged and the DELETE is queued
                deletedEntries = entryList().count { it.getString(SyncQueue.KIND) == "DELETE" }
                flagged = findRecord(ACCOUNTS, "local_1")?.optBoolean(SyncTarget.LOCALLY_DELETED) == true
            }
        }

        val sync = runQueueSync()

        assertEquals(1, deletedEntries)
        assertTrue(flagged)
        assertEquals(SyncState.Status.DONE, sync.status)
        // The DELETE was queued after the run read the queue: it waits for the next run, remapped to the server id
        assertEquals(listOf("POST Account"), client.requestLines())
        val delete = entryList().single()
        assertEquals("DELETE", delete.getString(SyncQueue.KIND))
        assertEquals("001SERVER", delete.getString(SyncQueue.RECORD_ID))
        assertEquals(SyncState.Status.DONE, runQueueSync().status)
        assertEquals(listOf("POST Account", "DELETE Account/001SERVER"), client.requestLines())
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_1"))
        assertNull(findRecord(ACCOUNTS, "001SERVER"))
    }

    @Test
    fun test_givenRootCreateInFlightWithChild_whenDeleteLocalRoot_thenFallbackAndChildUntouched() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_p", "AccountId"))
        client.nextIds.addAll(listOf("001P", "003C"))
        var kinds: List<String> = emptyList()
        var childRow: JSONObject? = null
        client.onRequest = {
            if (client.requests.size == 1) {
                manager.deleteLocal(ACCOUNTS, "local_p")
                kinds = entryList().map { it.getString(SyncQueue.RECORD_ID) + ":" + it.getString(SyncQueue.KIND) }
                childRow = findRecord(CONTACTS, "local_c")
            }
        }

        val sync = runQueueSync()

        assertEquals(listOf("local_p:CREATE", "local_c:CREATE", "local_p:DELETE"), kinds)
        assertNotNull(childRow)
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "POST Contact"), client.requestLines())
        assertEquals("001P", client.requests[1].getRequestBodyAsJson().getString("AccountId"))
        assertEquals(SyncState.Status.DONE, runQueueSync().status)
        assertEquals(listOf("POST Account", "POST Contact", "DELETE Account/001P"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenOtherCreateInFlight_whenDeleteLocalOfUnstartedChild_thenStillRemovedWithoutDelete() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_p", "AccountId"))
        var kinds: List<String> = emptyList()
        client.onRequest = {
            if (client.requests.size == 1) {
                manager.deleteLocal(CONTACTS, "local_c")
                kinds = entryList().map { it.getString(SyncQueue.RECORD_ID) + ":" + it.getString(SyncQueue.KIND) }
            }
        }

        val sync = runQueueSync()

        assertEquals(listOf("local_p:CREATE"), kinds)
        assertNull(findRecord(CONTACTS, "local_c"))
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account"), client.requestLines())
    }

    @Test
    fun test_givenCreateDiscardedBeforeSend_whenMarkInFlight_thenRefusedAndNothingMarked() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        val entryId = entryList().first().getLong(SmartStore.SOUP_ENTRY_ID)
        manager.deleteLocal(ACCOUNTS, "local_1")

        assertEquals(false, SyncQueue.markInFlight(store, entryId, ACCOUNTS, "local_1"))
        manager.createLocal(ACCOUNTS, account("local_1"))
        manager.deleteLocal(ACCOUNTS, "local_1")
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCreateRemovedAfterReplayLoadedItBeforeMark_whenSyncUp_thenNothingSent() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        QueueSyncUpTask.beforeInFlightMark = { manager.deleteLocal(ACCOUNTS, "local_1") }
        try {
            val sync = runQueueSync()

            assertEquals(SyncState.Status.DONE, sync.status)
            assertEquals(0, client.requests.size)
            assertEquals(0, queueEntries().length())
            assertNull(findRecord(ACCOUNTS, "local_1"))
        } finally {
            QueueSyncUpTask.beforeInFlightMark = null
        }
    }

    @Test
    fun test_givenStoreErrorOnPreSendRead_whenSyncUp_thenSyncFailsNothingSentAndNothingMarked() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_p", "AccountId"))
        // The queue soup disappears between the read of the entry and the mark: the read in markInFlight fails
        QueueSyncUpTask.beforeInFlightMark = { store.dropSoup(SyncQueue.QUEUE_SOUP) }
        try {
            val sync = runQueueSync()

            assertEquals(SyncState.Status.FAILED, sync.status)
            assertEquals(0, client.requests.size)
            assertEquals(false, SyncQueue.isInFlight(store, ACCOUNTS, "local_p"))
            assertEquals(false, SyncQueue.isInFlight(store, CONTACTS, "local_c"))
        } finally {
            QueueSyncUpTask.beforeInFlightMark = null
        }
    }

    @Test
    fun test_givenUpsertRejected_whenDeleteLocalDuringDestinationLookup_thenCascade() {
        manager.createLocal(ACCOUNTS, account("local_p").put("ExtId__c", "ext-1"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_p", "AccountId"))
        manager.createLocal(ACCOUNTS, account("local_2"))
        client.responder = { if (it.method == RestMethod.PATCH) Reply(400, REJECTED) else null }
        var lookups = 0
        var kinds: List<String> = emptyList()
        client.onRequest = {
            if (it.method == RestMethod.GET) {
                if (lookups++ == 0) {
                    manager.deleteLocal(ACCOUNTS, "local_p")
                    kinds = entryList().map { e -> e.getString(SyncQueue.RECORD_ID) + ":" + e.getString(SyncQueue.KIND) }
                }
            }
        }

        runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertTrue("a destination lookup was expected", lookups > 0)
        assertTrue(kinds.toString(), kinds.none { it.startsWith("local_p") || it.startsWith("local_c") })
        assertNull(findRecord(CONTACTS, "local_c"))
    }

    @Test
    fun test_givenCreateAnswered_whenLaterUnsentRecordDeleted_thenCascadeAgain() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        assertEquals(SyncState.Status.DONE, runQueueSync().status)
        manager.createLocal(ACCOUNTS, account("local_1"))

        manager.deleteLocal(ACCOUNTS, "local_1")

        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCreateRejected_whenSameLocalIdCreatedAndDeleted_thenCascade() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        manager.deleteLocal(ACCOUNTS, "local_1")
        manager.createLocal(ACCOUNTS, account("local_1"))

        manager.deleteLocal(ACCOUNTS, "local_1")

        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCreateRequestThrows_whenDeleteLocalAfterwards_thenCascade() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        client.responder = { throw java.io.IOException("offline") }
        assertEquals(SyncState.Status.FAILED, runQueueSync().status)
        assertEquals(1, client.requests.size)

        manager.deleteLocal(ACCOUNTS, "local_1")

        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_1"))
    }

    // endregion

    private fun entryList(): List<JSONObject> = queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it) } }

    private fun statuses(): List<String> = entryList().map { it.getString(SyncQueue.STATUS) }

    private fun runQueueSync(
        target: QueueSyncUpTarget = QueueSyncUpTarget(),
        options: SyncOptions = SyncOptions.optionsForSyncUp(emptyList()),
    ): SyncState {
        val sync = manager.createSyncUp(target as SyncUpTarget, options, SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        while (true) {
            val state = callbacks.getNextSyncUpdate(sync.id)
            if (state.status != SyncState.Status.RUNNING && state.status != SyncState.Status.NEW) return state
        }
    }

    private fun findRecord(soupName: String, id: String): JSONObject? =
        store.query(QuerySpec.buildExactQuerySpec(soupName, "Id", id, null, null, 10), 0).optJSONObject(0)

    private fun queueEntries(): JSONArray = store.query(
        QuerySpec.buildAllQuerySpec(SyncQueue.QUEUE_SOUP, SyncQueue.SEQUENCE, QuerySpec.Order.ascending, 100),
        0
    )

    private fun insertCleanRecord(soup: String, id: String, type: String, extra: Map<String, Any> = emptyMap()) {
        val record = JSONObject()
            .put("Id", id)
            .put("Name", "name-$id")
            .put("attributes", JSONObject().put("type", type))
            .put(SyncTarget.LOCAL, false)
            .put(SyncTarget.LOCALLY_CREATED, false)
            .put(SyncTarget.LOCALLY_UPDATED, false)
            .put(SyncTarget.LOCALLY_DELETED, false)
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
        private const val DB_NAME = "queueParentLinksTestDb"
        private const val ACCOUNTS = "accounts"
        private const val CONTACTS = "contacts"
        private const val REJECTED = """[{"errorCode":"INVALID_FIELD","message":"bad value"}]"""
    }
}
