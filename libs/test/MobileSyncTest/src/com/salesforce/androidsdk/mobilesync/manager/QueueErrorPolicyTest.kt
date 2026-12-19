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
import java.io.IOException

/**
 * Tests of the error policy of the sync up change queue (PARK / STOP, maxAttempts, 404 on update, parked entries).
 * Network-free: requests go to a fake rest client, records live in a global store.
 */
@RunWith(AndroidJUnit4::class)
class QueueErrorPolicyTest {

    private lateinit var store: SmartStore
    private lateinit var manager: SyncManager
    private lateinit var client: FakeRestClient

    @Before
    fun setUp() {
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
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
    }

    // region PARK (criteria 1, 2, 3, 9, 15)

    @Test
    fun test_givenRejectedEntryUnderPark_whenSyncUp_thenEntryAndDependantsParkedOthersSent() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        insertCleanRecord(ACCOUNTS, "001S", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "r2"))
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "s1"))
        client.responder = { if (it.path.endsWith("001R")) Reply(400, REJECTED) else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001S"), client.requestLines())
        val entries = queueEntries()
        assertEquals(2, entries.length()) // the entry of S was sent and removed
        val e1 = entries.getJSONObject(0)
        val e2 = entries.getJSONObject(1)
        assertEquals("PARKED", e1.getString(SyncQueue.STATUS))
        assertEquals("PARKED", e2.getString(SyncQueue.STATUS))
        assertFalse(e1.isNull(SyncQueue.LAST_ERROR))
        assertEquals(1, e1.getInt(SyncQueue.ATTEMPTS))
        assertTrue(e2.isNull(SyncQueue.LAST_ERROR))
        assertEquals(0, e2.optInt(SyncQueue.ATTEMPTS, 0))
    }

    @Test
    fun test_givenRejectedCreateOfParent_whenSyncUp_thenWholeDependencyChainParked() {
        insertCleanRecord(ACCOUNTS, "001X", "Account")
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.updateLocal(ACCOUNTS, "local_p", JSONObject().put("Phone", "p2"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_p"))
        manager.updateLocal(CONTACTS, "local_c", JSONObject().put("LastName", "c2"))
        manager.createLocal(CONTACTS, contact("local_g").put("ReportsToId", "local_c"))
        manager.updateLocal(ACCOUNTS, "001X", JSONObject().put("Name", "x1"))
        client.responder = { if (it.method == RestMethod.POST && it.path.endsWith("Account")) Reply(400, REJECTED) else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "PATCH Account/001X"), client.requestLines())
        assertEquals(List(5) { "PARKED" }, statuses()) // the entry of the unrelated record was sent and removed
    }

    @Test
    fun test_givenRejectedUpsertCreate_whenLaterUpsertSameExternalIdAndInconclusiveLookup_thenBothParked() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        manager.createLocal(ACCOUNTS, account("local_2").put("ExtId__c", "ext-1"))
        client.responder = { Reply(400, REJECTED) }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        // The upsert, then the destination lookup of the rejected one (something follows it): inconclusive (400)
        assertEquals(listOf(RestMethod.PATCH, RestMethod.GET), client.requests.map { it.method })
        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenRejectedUpsertCreate_whenLaterUpsertSameExternalIdAndLookupNotFound_thenBothParked() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        manager.createLocal(ACCOUNTS, account("local_2").put("ExtId__c", "ext-1"))
        client.responder = { if (it.method == RestMethod.GET) Reply(404, NOT_FOUND) else Reply(400, REJECTED) }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(RestMethod.PATCH, RestMethod.GET), client.requests.map { it.method })
        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenOnlyParkedEntries_whenSyncUpAgain_thenNothingSentAndDone() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { Reply(400, REJECTED) }
        val first = runQueueSync()
        client.requests.clear()
        client.responder = null

        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(0, second.totalSize)
        assertEquals(0, client.requests.size)
        assertEquals(listOf("PARKED"), statuses())
    }

    @Test
    fun test_givenParkedEntry_whenNewUpdateLocal_thenNewEntryParkedWithoutSending() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        client.requests.clear()
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "p"))
        assertEquals(listOf("PARKED", "PENDING"), statuses())

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.size)
        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenParkedCreate_whenDeleteLocalOfNeverSyncedRecord_thenRecordAndAllEntriesGone() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        client.requests.clear()
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Phone", "p"))

        manager.deleteLocal(ACCOUNTS, "local_1")
        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.size)
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_1"))
    }

    @Test
    fun test_givenUnparkedEntries_whenSyncUp_thenSentInSequenceOrder() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "r2"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        client.requests.clear()
        client.responder = null
        unparkAll()

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001R"), client.requestLines())
        assertEquals("r1", client.requests[0].getRequestBodyAsJson().getString("Name"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenChildRejectedUnderPark_whenSyncUp_thenOnlyChildParked() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_p"))
        client.nextIds.add("001NEW")
        client.responder = { if (it.path.endsWith("Contact")) Reply(400, REJECTED) else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "POST Contact"), client.requestLines())
        assertEquals(listOf("PARKED"), statuses())
        assertNotNull(findRecord(ACCOUNTS, "001NEW"))
    }

    // endregion

    // region STOP (criteria 4, 16e)

    @Test
    fun test_givenRejectedEntryUnderStop_whenSyncUp_thenSyncFailsEntryStaysPendingAndLaterUntouched() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        insertCleanRecord(ACCOUNTS, "001S", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "s1"))
        client.responder = { Reply(400, REJECTED) }
        val target = QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP)

        val sync = runQueueSync(target)

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(1, client.requests.size)
        val entries = queueEntries()
        assertEquals(listOf("PENDING", "PENDING"), statuses())
        assertEquals(1, entries.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertFalse(entries.getJSONObject(0).isNull(SyncQueue.LAST_ERROR))

        client.responder = null
        client.requests.clear()
        val resync = runResync(sync)
        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(listOf("PATCH Account/001R", "PATCH Account/001S"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenLocalProblemEntryUnderStop_whenSyncUp_thenSyncFails() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        store.delete(ACCOUNTS, store.lookupSoupEntryId(ACCOUNTS, "Id", "001R"))

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(0, client.requests.size)
    }

    // endregion

    // region Transient errors and maxAttempts (criteria 5, 6, 16f)

    @Test
    fun test_givenTransientErrors_whenSyncUp_thenSyncFailsEntryPendingNothingParked() {
        val replies = listOf(
            Reply(500, "[]"), Reply(401, "[]"), Reply(408, "[]"), Reply(429, "[]"),
            Reply(403, """[{"errorCode":"REQUEST_LIMIT_EXCEEDED","message":"limit"}]""")
        )
        for ((i, reply) in replies.withIndex()) {
            val id = "001T$i"
            insertCleanRecord(ACCOUNTS, id, "Account")
            manager.updateLocal(ACCOUNTS, id, JSONObject().put("Name", "n"))
            client.responder = { reply }

            val sync = runQueueSync()

            assertEquals("status ${reply.status}", SyncState.Status.FAILED, sync.status)
            assertEquals("status ${reply.status}", listOf("PENDING"), statuses())
            assertEquals("status ${reply.status}", 1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
            store.delete(SyncQueue.QUEUE_SOUP, queueEntries().getJSONObject(0).getLong(SmartStore.SOUP_ENTRY_ID))
        }
    }

    @Test
    fun test_givenNoResponse_whenSyncUp_thenSyncFailsEntryPending() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { throw IOException("offline") }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(listOf("PENDING"), statuses())
        assertEquals(1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenMaxAttemptsTwo_whenTransientErrorTwice_thenEntryAndDependantsParkedSyncStillFailsThenNextRunContinues() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        insertCleanRecord(ACCOUNTS, "001S", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "r2"))
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "s1"))
        client.responder = { Reply(500, "[]") }
        val target = QueueSyncUpTarget(maxAttempts = 2)

        val first = runQueueSync(target)
        assertEquals(SyncState.Status.FAILED, first.status)
        assertEquals(listOf("PENDING", "PENDING", "PENDING"), statuses())
        val second = runResync(first)
        assertEquals(SyncState.Status.FAILED, second.status)
        assertEquals(listOf("PARKED", "PARKED", "PENDING"), statuses())

        client.responder = null
        client.requests.clear()
        val third = runResync(second)
        assertEquals(SyncState.Status.DONE, third.status)
        assertEquals(listOf("PATCH Account/001S"), client.requestLines())
    }

    @Test
    fun test_givenMaxAttemptsZero_whenManyTransientErrors_thenNeverParked() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { Reply(500, "[]") }
        var sync = runQueueSync()
        repeat(4) { sync = runResync(sync) }

        assertEquals(listOf("PENDING"), statuses())
        assertEquals(5, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
    }

    // endregion

    // region 404 on update (criteria 11, 12, 13)

    @Test
    fun test_given404OnDelete_whenSyncUp_thenSuccess() {
        insertCleanRecord(ACCOUNTS, "001D", "Account")
        manager.deleteLocal(ACCOUNTS, "001D")
        client.responder = { Reply(404, NOT_FOUND) }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_given404OnUpdateWithLeaveIfChanged_whenSyncUp_thenParkedWithServerError() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Phone", "u2"))
        client.responder = { Reply(404, NOT_FOUND) }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.LEAVE_IF_CHANGED))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, client.requests.size)
        assertEquals(listOf("PARKED", "PARKED"), statuses())
        assertTrue(queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR).contains("NOT_FOUND"))
    }

    @Test
    fun test_given404OnUpdateWithOverwriteAndFieldlist_whenSyncUp_thenRecordRecreatedAndEntriesRemapped() {
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("Phone" to "123", "Secret" to "no"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "001U"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Phone", "456"))
        client.nextIds.add("001NEW")
        client.responder = { if (it.path.endsWith("Account/001U") && it.method.name == "PATCH" && client.requests.size == 1) Reply(404, NOT_FOUND) else null }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name", "Phone"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        val lines = client.requestLines()
        assertEquals("PATCH Account/001U", lines[0])
        assertEquals("POST Account", lines[1])
        val body = client.requests[1].getRequestBodyAsJson()
        assertEquals(setOf("Name", "Phone"), body.keys().asSequence().toSet())
        assertNull(findRecord(ACCOUNTS, "001U"))
        assertNotNull(findRecord(ACCOUNTS, "001NEW"))
        assertTrue(lines.contains("PATCH Account/001NEW"))
        assertTrue(lines.contains("POST Contact"))
        val contactBody = client.requests[lines.indexOf("POST Contact")].getRequestBodyAsJson()
        assertEquals("001NEW", contactBody.getString("AccountId"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_given404OnUpdateOfEighteenCharId_whenLaterContactReferencesItByFifteenChars_thenRecreateRewritesTheReference() {
        insertCleanRecord(ACCOUNTS, "001U00000000001AAA", "Account", mapOf("Phone" to "123"))
        manager.updateLocal(ACCOUNTS, "001U00000000001AAA", JSONObject().put("Name", "u1"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "001U00000000001"))
        client.nextIds.add("001NEW")
        client.responder = { if (it.path.endsWith("Account/001U00000000001AAA") && it.method.name == "PATCH") Reply(404, NOT_FOUND) else null }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name", "Phone"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        val lines = client.requestLines()
        val post = lines.indexOf("POST Contact")
        assertTrue(lines.toString(), post >= 0)
        assertEquals("001NEW", client.requests[post].getRequestBodyAsJson().getString("AccountId"))
    }

    @Test
    fun test_givenUpdateInFlight_whenReferenceRemappedMeanwhileAndTransientError_thenRemapKept() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "u").put("ParentId", "local_a"))
        client.responder = { Reply(503, "[]") }
        client.onRequest = {
            val rows = (0 until queueEntries().length()).map { i -> queueEntries().getJSONObject(i) }
            val row = rows.first { e -> e.getString(SyncQueue.RECORD_ID) == "001A" }
            row.getJSONObject(SyncQueue.CHANGES).put("ParentId", "001SERVER")
            store.update(SyncQueue.QUEUE_SOUP, row, row.getLong(SmartStore.SOUP_ENTRY_ID))
        }

        runQueueSync(QueueSyncUpTarget(maxAttempts = 5))

        val row = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }.first { it.getString(SyncQueue.RECORD_ID) == "001A" }
        assertEquals("001SERVER", row.getJSONObject(SyncQueue.CHANGES).getString("ParentId"))
        assertEquals(1, row.getInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenUpdateInFlight_whenReferenceRemappedMeanwhileAndPermanentError_thenRemapKept() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "u").put("ParentId", "local_a"))
        client.responder = { Reply(400, REJECTED) }
        client.onRequest = {
            val row = (0 until queueEntries().length()).map { i -> queueEntries().getJSONObject(i) }.first { e -> e.getString(SyncQueue.RECORD_ID) == "001A" }
            row.getJSONObject(SyncQueue.CHANGES).put("ParentId", "001SERVER")
            store.update(SyncQueue.QUEUE_SOUP, row, row.getLong(SmartStore.SOUP_ENTRY_ID))
        }

        runQueueSync()

        val row = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }.first { it.getString(SyncQueue.RECORD_ID) == "001A" }
        assertEquals("PARKED", row.getString(SyncQueue.STATUS))
        assertEquals("001SERVER", row.getJSONObject(SyncQueue.CHANGES).getString("ParentId"))
    }

    @Test
    fun test_given404OnRename_whenLaterReparentToParkedAccount_thenNotRecreatedAndParked() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(CONTACTS, "003C", "Contact", mapOf("LastName" to "old", "AccountId" to "001X"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "u"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // the Account update is rejected and parked, in an earlier run
        client.requests.clear()
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "renamed"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "001A"))
        client.nextIds.add("003NEW")
        client.responder = {
            when {
                it.path.endsWith("Account/001A") -> Reply(400, REJECTED)
                it.path.endsWith("Contact/003C") && it.method.name == "PATCH" -> Reply(404, NOT_FOUND)
                else -> null
            }
        }

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("LastName", "AccountId"), MergeMode.OVERWRITE))

        val lines = client.requestLines()
        val post = lines.indexOf("POST Contact")
        // Not re-created (nothing is lost or sent early): parked with the entries behind it
        assertEquals(lines.toString(), -1, post)
        assertTrue(statuses().contains("PARKED"))
    }

    @Test
    fun test_given404OnRename_whenLaterReparentToLocalAccount_thenNotRecreatedAndParked() {
        insertCleanRecord(CONTACTS, "003C", "Contact", mapOf("LastName" to "old"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "renamed"))
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "local_a"))
        client.nextIds.add("003NEW")
        client.responder = { if (it.path.endsWith("Contact/003C") && it.method.name == "PATCH") Reply(404, NOT_FOUND) else null }

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("LastName", "AccountId"), MergeMode.OVERWRITE))

        val lines = client.requestLines()
        val post = lines.indexOf("POST Contact")
        // Not re-created (nothing is lost or sent early): parked with the entries behind it
        assertEquals(lines.toString(), -1, post)
        assertTrue(statuses().contains("PARKED"))
    }

    @Test
    fun test_given404OnRename_whenParkedAccountCachedIn18CharForm_thenNotRecreatedAndParked() {
        insertCleanRecord(ACCOUNTS, "001A00000000001", "Account")
        insertCleanRecord(CONTACTS, "003C", "Contact", mapOf("LastName" to "old", "AccountId" to "001X"))
        manager.updateLocal(ACCOUNTS, "001A00000000001", JSONObject().put("Name", "u"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // parked
        client.requests.clear()
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "renamed"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "001A00000000001AAA"))
        client.nextIds.add("003NEW")
        client.responder = { if (it.path.endsWith("Contact/003C") && it.method.name == "PATCH") Reply(404, NOT_FOUND) else null }

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("LastName", "AccountId"), MergeMode.OVERWRITE))

        val lines = client.requestLines()
        val post = lines.indexOf("POST Contact")
        // Not re-created (nothing is lost or sent early): parked with the entries behind it
        assertEquals(lines.toString(), -1, post)
        assertTrue(statuses().contains("PARKED"))
    }

    @Test
    fun test_givenParkedUpsertOfLocalRecordDeletedSince_whenLookupWouldFail_thenDeleteDoesNotNeedTheNetwork() {
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "X"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // the upsert is rejected and parked
        manager.deleteLocal(ACCOUNTS, "local_a")
        client.requests.clear()
        client.responder = { if (it.method == RestMethod.GET) Reply(503, "[]") else null }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.count { it.method == RestMethod.GET })
        assertNull(findRecord(ACCOUNTS, "local_a"))
    }

    @Test
    fun test_given404OnUpdate_whenLookupToAccountCreatedEarlierInTheRun_thenRecreateKeepsTheServerId() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        insertCleanRecord(CONTACTS, "003C", "Contact", mapOf("LastName" to "old"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "local_a"))
        client.nextIds.add("001NEW")
        client.nextIds.add("003NEW")
        client.responder = { if (it.path.endsWith("Contact/003C") && it.method.name == "PATCH") Reply(404, NOT_FOUND) else null }

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("LastName", "AccountId"), MergeMode.OVERWRITE))

        val lines = client.requestLines()
        val post = lines.indexOf("POST Contact")
        assertTrue(lines.toString(), post >= 0)
        assertEquals("001NEW", client.requests[post].getRequestBodyAsJson().optString("AccountId"))
    }

    @Test
    fun test_given404OnRename_whenReparentToDestinationOfParkedUpsert_thenNotRecreatedAndParked() {
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "X"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // the upsert is parked
        client.requests.clear()
        insertCleanRecord(CONTACTS, "003C", "Contact", mapOf("LastName" to "old", "AccountId" to "001X"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "renamed"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "001A00000000001"))
        client.nextIds.add("003NEW")
        client.responder = {
            when {
                it.method == RestMethod.GET -> Reply(200, """{"Id":"001A00000000001"}""")
                it.path.endsWith("Contact/003C") && it.method.name == "PATCH" -> Reply(404, NOT_FOUND)
                else -> null
            }
        }

        runQueueSync(QueueSyncUpTarget("ExtId__c"), SyncOptions.optionsForSyncUp(listOf("LastName", "AccountId"), MergeMode.OVERWRITE))

        val lines = client.requestLines()
        val post = lines.indexOf("POST Contact")
        // Not re-created (nothing is lost or sent early): parked with the entries behind it
        assertEquals(lines.toString(), -1, post)
        assertTrue(statuses().contains("PARKED"))
    }

    @Test
    fun test_givenUpsertRejectedInThisRun_whenLocalRecordDeletedAfterIt_thenDeleteDoesNotNeedTheNetwork() {
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "X"))
        manager.deleteLocal(ACCOUNTS, "local_a")
        client.responder = { if (it.method == RestMethod.GET) Reply(503, "[]") else Reply(400, REJECTED) }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.count { it.method == RestMethod.GET })
        assertNull(findRecord(ACCOUNTS, "local_a"))
    }

    @Test
    fun test_given404OnRename_whenLinkedAccountHasParkedUpdate_thenNotRecreatedAndParked() {
        insertCleanRecord(ACCOUNTS, "001A00000000001", "Account")
        insertCleanRecord(CONTACTS, "003C", "Contact", mapOf("LastName" to "old", "AccountId" to "001A00000000001"))
        manager.updateLocal(ACCOUNTS, "001A00000000001", JSONObject().put("Name", "u"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // an unrelated update of the Account is parked
        client.requests.clear()
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "renamed"))
        client.responder = { if (it.path.endsWith("Contact/003C") && it.method.name == "PATCH") Reply(404, NOT_FOUND) else null }

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("LastName", "AccountId"), MergeMode.OVERWRITE))

        // Neither re-created unlinked (the relationship would be lost, the record marked clean) nor with the link
        assertEquals(client.requestLines().toString(), -1, client.requestLines().indexOf("POST Contact"))
        assertTrue(queueEntries().getJSONObject(1).getString(SyncQueue.LAST_ERROR).contains("not re-created"))
    }

    @Test
    fun test_given404OnRename_whenReparentToAccountWhoseUpsertDestinationIsStale_thenNotRecreatedAndParked() {
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "X"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // the upsert for key X is parked
        client.requests.clear()
        insertCleanRecord(ACCOUNTS, "001B00000000002", "Account", mapOf("ExtId__c" to "Y"))
        insertCleanRecord(CONTACTS, "003C", "Contact", mapOf("LastName" to "old", "AccountId" to "001X"))
        manager.updateLocal(ACCOUNTS, "001B00000000002", JSONObject().put("ExtId__c", "X")) // gives the key X to B
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "renamed"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "001B00000000002"))
        client.responder = {
            when {
                it.method == RestMethod.GET -> Reply(404, NOT_FOUND)
                it.path.endsWith("Contact/003C") && it.method.name == "PATCH" -> Reply(404, NOT_FOUND)
                else -> null
            }
        }

        runQueueSync(QueueSyncUpTarget("ExtId__c"), SyncOptions.optionsForSyncUp(listOf("LastName", "AccountId", "ExtId__c"), MergeMode.OVERWRITE))

        assertEquals(client.requestLines().toString(), -1, client.requestLines().indexOf("POST Contact"))
    }

    @Test
    fun test_givenParkedUpsertOfLocalRecord_whenDeleteQueuedWhileEarlierUpdateInFlight_thenRefreshNeedsNoLookup() {
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "X"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync(QueueSyncUpTarget("ExtId__c")) // parked
        client.requests.clear()
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b"))
        var deleted = false
        client.onRequest = {
            if (it.method.name == "PATCH" && !deleted) {
                deleted = true
                manager.deleteLocal(ACCOUNTS, "local_a")
            }
        }
        client.responder = {
            when {
                it.method == RestMethod.GET -> if (client.requests.count { r -> r.method == RestMethod.GET } > 1) Reply(503, "[]") else Reply(404, NOT_FOUND)
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, client.requests.count { it.method == RestMethod.GET })
    }

    @Test
    fun test_given404OnUpdates_whenExternalKeyIsOldIdOfRecreatedRecord_thenKeySentAsStored() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account", mapOf("ExtId__c" to "001A"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b"))
        client.nextIds.add("001NEW")
        client.nextIds.add("002NEW")
        client.responder = { if (it.method.name == "PATCH" && (it.path.endsWith("Account/001A") || it.path.endsWith("Account/001B"))) Reply(404, NOT_FOUND) else null }

        runQueueSync(QueueSyncUpTarget("ExtId__c"), SyncOptions.optionsForSyncUp(listOf("Name", "ExtId__c"), MergeMode.OVERWRITE))

        val posts = client.requests.filter { it.method.name == "POST" }
        assertEquals(2, posts.size)
        // The external key of B is a value, not a reference: the old id of A is not mapped to the id of its re-creation
        assertEquals("001A", posts[1].getRequestBodyAsJson().getString("ExtId__c"))
    }

    @Test
    fun test_given404OnUpdate_whenReferenceRewrittenBySyncDownWhileInFlight_thenRecreateUsesTheCurrentReference() {
        insertCleanRecord(CONTACTS, "003C", "Contact", mapOf("LastName" to "old"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "local_a"))
        client.nextIds.add("003NEW")
        client.onRequest = {
            if (it.method.name == "PATCH" && it.path.endsWith("Contact/003C")) {
                // A sync down replaced the local Account: the queued reference is the server id now
                val row = (0 until queueEntries().length()).map { i -> queueEntries().getJSONObject(i) }.first()
                row.getJSONObject(SyncQueue.CHANGES).put("AccountId", "001A00000000009")
                store.update(SyncQueue.QUEUE_SOUP, row, row.getLong(SmartStore.SOUP_ENTRY_ID))
            }
        }
        client.responder = { if (it.path.endsWith("Contact/003C") && it.method.name == "PATCH") Reply(404, NOT_FOUND) else null }

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("LastName", "AccountId"), MergeMode.OVERWRITE))

        val post = client.requestLines().indexOf("POST Contact")
        assertTrue(client.requestLines().toString(), post >= 0)
        assertEquals("001A00000000009", client.requests[post].getRequestBodyAsJson().optString("AccountId"))
    }

    @Test
    fun test_given404OnUpdateWithOverwrite_whenFieldClearedOffline_thenRecreateSendsExplicitNull() {
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("Phone" to "123"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1").put("Phone", JSONObject.NULL))
        client.nextIds.add("001NEW")
        client.responder = { if (it.path.endsWith("Account/001U") && it.method.name == "PATCH" && client.requests.size == 1) Reply(404, NOT_FOUND) else null }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name", "Phone"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        val body = client.requests[1].getRequestBodyAsJson()
        assertEquals("POST Account", client.requestLines()[1])
        // The cleared field is sent as null (like a PATCH or a CREATE does): the server must not apply its default
        assertTrue(body.toString(), body.has("Phone") && body.isNull("Phone"))
    }

    @Test
    fun test_given404OnUpdateWithOverwrite_whenStopRequestedDuringUpdate_thenNoRecreateAndSyncStopped() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        client.responder = { Reply(404, NOT_FOUND) }
        client.onRequest = { manager.stop() }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.STOPPED, sync.status)
        assertEquals(listOf("PATCH Account/001U"), client.requestLines())
        assertEquals(listOf("PENDING"), statuses())
    }

    @Test
    fun test_given404OnUpdate_whenCachedExternalIdMatchesOlderParkedUpsert_thenNoRecreate() {
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("ExtId__c" to "x1"))
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", "x1")) // older upsert, rejected
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "newer")) // record deleted on the server
        client.responder = {
            when {
                it.path.endsWith("ExtId__c/x1") && it.method == RestMethod.PATCH -> Reply(400, REJECTED)
                it.method == RestMethod.GET -> Reply(404, NOT_FOUND)
                it.path.endsWith("Account/001U") -> Reply(404, NOT_FOUND)
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"), SyncOptions.optionsForSyncUp(listOf("Name", "ExtId__c"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        // Re-creating the record would let the older upsert, once repaired, overwrite the newer edit
        assertEquals(client.requestLines().toString(), 0, client.requestLines().count { it.startsWith("POST") })
        assertEquals(client.requestLines().toString(), listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_given404OnUpdate_whenCachedExternalIdMatchesOlderParkedUpsertAndLaterEditOfOtherField_thenNoRecreate() {
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("ExtId__c" to "x1"))
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "old").put("ExtId__c", "x1")) // older upsert, rejected
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "new")) // record deleted on the server
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Phone", "p")) // later edit of another field
        client.responder = {
            when {
                it.path.endsWith("ExtId__c/x1") && it.method == RestMethod.PATCH -> Reply(400, REJECTED)
                it.method == RestMethod.GET -> Reply(404, NOT_FOUND)
                it.path.endsWith("Account/001U") -> Reply(404, NOT_FOUND)
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"), SyncOptions.optionsForSyncUp(listOf("Name", "Phone", "ExtId__c"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(client.requestLines().toString(), 0, client.requestLines().count { it.startsWith("POST") })
    }

    @Test
    fun test_given404OnUpdateWithOverwrite_whenEntryDroppedByASyncDownWhileInFlight_thenNoRecreate() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        client.responder = { Reply(404, NOT_FOUND) }
        client.onRequest = { SyncQueue.dropEntries(store, ACCOUNTS, listOf("001U")) } // OVERWRITE sync down saved the record

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001U"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_given404OnUpdate_whenLaterEntryAssignsImpreciseExternalId_thenNoRecreate() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "n1"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("ExtId__c", java.math.BigDecimal("123456789012345.001")))
        client.responder = { if (it.path.endsWith("Account/001U")) Reply(404, NOT_FOUND) else null }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"), SyncOptions.optionsForSyncUp(listOf("Name", "ExtId__c"), MergeMode.OVERWRITE))

        assertEquals(client.requestLines().toString(), 0, client.requestLines().count { it.startsWith("POST") })
    }

    @Test
    fun test_given404OnUpdate_whenLaterEditOfTheRecordWasParkedAsDependant_thenNoRecreate() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1")) // rejected
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "First"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "Second").put("ParentId", "001A")) // parked: depends on A
        client.responder = {
            when {
                it.path.endsWith("Account/001A") -> Reply(400, REJECTED)
                it.path.endsWith("Account/001B") -> Reply(404, NOT_FOUND)
                else -> null
            }
        }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name", "ParentId"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        // The row holds the fields of the parked edit: posting it would send what the queue did not validate
        assertEquals(client.requestLines().toString(), 0, client.requestLines().count { it.startsWith("POST") })
        assertEquals(listOf("PARKED", "PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_given404OnUpdate_whenNumericExternalIdMatchesOlderParkedUpsertKey_thenNoRecreate() {
        // Cached as the double 1.0E-5, the key of the upsert is its canonical form 0.00001
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("ExtId__c" to 1.0E-5))
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", java.math.BigDecimal("0.00001"))) // older upsert, rejected
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "newer")) // record deleted on the server
        client.responder = {
            when {
                it.path.contains("ExtId__c/") && it.method == RestMethod.PATCH -> Reply(400, REJECTED)
                it.method == RestMethod.GET -> Reply(404, NOT_FOUND)
                it.path.endsWith("Account/001U") -> Reply(404, NOT_FOUND)
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"), SyncOptions.optionsForSyncUp(listOf("Name", "ExtId__c"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(client.requestLines().toString(), 0, client.requestLines().count { it.startsWith("POST") })
        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenDeleteDroppedByASyncDownWhileInFlight_whenAnEditWasQueuedMeanwhile_thenDeleteSuccessKeepsRecordAndEdit() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.deleteLocal(ACCOUNTS, "001U")
        client.responder = { Reply(204, "") }
        var done = false
        client.onRequest = {
            if (!done) {
                done = true
                SyncQueue.dropEntries(store, ACCOUNTS, listOf("001U")) // OVERWRITE sync down saved the record, clean
                findRecord(ACCOUNTS, "001U")!!.let {
                    store.update(ACCOUNTS, it.put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_DELETED, false), it.getLong(SmartStore.SOUP_ENTRY_ID))
                }
                manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "edited")) // the app edits it again
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertNotNull(findRecord(ACCOUNTS, "001U"))
        assertEquals(1, queueEntries().length())
        assertEquals("UPDATE", queueEntries().getJSONObject(0).getString(SyncQueue.KIND))
    }

    @Test
    fun test_givenMaxAttemptsReachedByUpsert_whenLaterEditOfOtherRecordAssignsItsKeyWithOtherFields_thenParkedAsDependant() {
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", "K"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "n").put("ExtId__c", "K"))
        client.responder = { if (it.method == RestMethod.GET) Reply(404, NOT_FOUND) else Reply(503, "[]") }

        runQueueSync(QueueSyncUpTarget("ExtId__c", maxAttempts = 1))

        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_given404OnUpdate_whenTheOnlyEntryAssignsTheExternalId_thenNoRecreate() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("ExtId__c", "X"))
        client.responder = { if (it.path.endsWith("Account/001U")) Reply(404, NOT_FOUND) else null }

        runQueueSync(QueueSyncUpTarget("ExtId__c"), SyncOptions.optionsForSyncUp(listOf("Name", "ExtId__c"), MergeMode.OVERWRITE))

        assertEquals(client.requestLines().toString(), 0, client.requestLines().count { it.startsWith("POST") })
        assertEquals(listOf("PARKED"), statuses())
    }

    @Test
    fun test_givenRecreateInFlight_whenSyncDownDropsTheEntryAndAnEditIsQueued_thenRowAndNewEditKeepTheOldId() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        client.nextIds.add("001NEW")
        client.responder = { if (it.path.endsWith("Account/001U")) Reply(404, NOT_FOUND) else null }
        client.onRequest = {
            if (it.method == RestMethod.POST) {
                SyncQueue.dropEntries(store, ACCOUNTS, listOf("001U")) // OVERWRITE sync down saved the record
                manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "later"))
            }
        }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertNotNull(findRecord(ACCOUNTS, "001U"))
        assertNull(findRecord(ACCOUNTS, "001NEW"))
        assertEquals(1, queueEntries().length())
        assertEquals("001U", queueEntries().getJSONObject(0).getString(SyncQueue.RECORD_ID))
    }

    @Test
    fun test_givenPermanentErrorInFlight_whenSyncDownDropsTheEntry_thenReplayGoesOn() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        insertCleanRecord(ACCOUNTS, "001V", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        manager.updateLocal(ACCOUNTS, "001V", JSONObject().put("Name", "v1"))
        client.responder = { if (it.path.endsWith("Account/001U")) Reply(400, REJECTED) else null }
        var done = false
        client.onRequest = { if (!done) { done = true; SyncQueue.dropEntries(store, ACCOUNTS, listOf("001U")) } }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(client.requestLines().toString(), client.requestLines().contains("PATCH Account/001V"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCreateInFlight_whenSyncDownReplacesTheRowAndDropsTheEntry_thenRowKeepsTheSyncDownIdAndNewEdit() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        client.nextIds.add("001T")
        client.onRequest = {
            if (it.method == RestMethod.POST) {
                // OVERWRITE sync down matched the record by another key: the row is the server record, the CREATE is dropped
                SyncQueue.dropEntries(store, ACCOUNTS, listOf("local_a"))
                findRecord(ACCOUNTS, "local_a")!!.let { row ->
                    store.update(
                        ACCOUNTS,
                        row.put("Id", "001S").put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false),
                        row.getLong(SmartStore.SOUP_ENTRY_ID)
                    )
                }
                manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "edited"))
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertNotNull(findRecord(ACCOUNTS, "001S"))
        assertNull(findRecord(ACCOUNTS, "001T"))
        assertEquals(1, queueEntries().length())
        assertEquals("001S", queueEntries().getJSONObject(0).getString(SyncQueue.RECORD_ID))
    }

    @Test
    fun test_givenUpsertDeferredAfterItsLookup_whenQueuedEntryRewrittenMeanwhile_thenParkingKeepsTheRewrite() {
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", "X")) // rejected, its destination is 001E
        manager.createLocal(ACCOUNTS, account("local_c").put("Name", "original").put("ExtId__c", "Y")) // also lands on 001E: deferred
        client.responder = {
            when {
                it.method == RestMethod.GET -> Reply(200, """{"Id":"001E"}""")
                else -> Reply(400, REJECTED)
            }
        }
        client.onRequest = {
            if (it.method == RestMethod.GET && it.path.contains("ExtId__c/Y")) {
                // A sync down remapped a reference of the queued entry while the lookup was in flight
                val row = queueEntries().let { entries -> (0 until entries.length()).map { i -> entries.getJSONObject(i) } }
                    .first { e -> e.getJSONObject(SyncQueue.CHANGES).optString("ExtId__c") == "Y" }
                row.getJSONObject(SyncQueue.CHANGES).put("Name", "rewritten")
                store.update(SyncQueue.QUEUE_SOUP, row, row.getLong(SmartStore.SOUP_ENTRY_ID))
            }
        }

        runQueueSync(QueueSyncUpTarget("ExtId__c"))

        val entry = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }
            .first { it.getJSONObject(SyncQueue.CHANGES).optString("ExtId__c") == "Y" }
        assertEquals("PARKED", entry.getString(SyncQueue.STATUS))
        assertEquals("rewritten", entry.getJSONObject(SyncQueue.CHANGES).getString("Name"))
    }

    @Test
    fun test_given404OnUpdateWithOverwriteWithoutFieldlist_whenSyncUp_thenParkedWithExplicitError() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        client.responder = { Reply(404, NOT_FOUND) }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, client.requests.size)
        assertEquals(listOf("PARKED"), statuses())
        assertTrue(queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR).contains("fieldlist"))
    }

    @Test
    fun test_given404OnUpdateWithOverwrite_whenRecreateRejected_thenParked() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        client.responder = { if (it.method.name == "PATCH") Reply(404, NOT_FOUND) else Reply(400, REJECTED) }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PARKED"), statuses())
        assertNotNull(findRecord(ACCOUNTS, "001U"))
    }

    @Test
    fun test_given404WithOtherErrorCode_whenUpdate_thenPlainPermanentError() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        client.responder = { Reply(404, """[{"errorCode":"NOT_FOUND_TYPE","message":"The requested resource does not exist"}]""") }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, client.requests.size)
        assertEquals(listOf("PARKED"), statuses())
    }

    @Test
    fun test_given404OnUpdateWithLeaveIfChangedUnderStop_whenSyncUp_thenStillParked() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        client.responder = { Reply(404, NOT_FOUND) }

        val sync = runQueueSync(
            QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP),
            SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.LEAVE_IF_CHANGED)
        )

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PARKED"), statuses())
    }

    @Test
    fun test_given404OnUpdateWithOverwriteWithoutFieldlistUnderStop_whenSyncUp_thenStillParked() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        client.responder = { Reply(404, NOT_FOUND) }

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PARKED"), statuses())
        assertTrue(queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR).contains("fieldlist"))
    }

    @Test
    fun test_givenEntityIsDeleted_whenRecreateKeepsExternalIdAndLaterDelete_thenDeleteTargetsNewId() {
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("ExtId__c" to "ext-9", "Secret" to "no"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        manager.deleteLocal(ACCOUNTS, "001U")
        client.nextIds.add("001NEW")
        var first = true
        client.responder = {
            if (first && it.method == RestMethod.PATCH) {
                first = false
                Reply(404, """[{"errorCode":"ENTITY_IS_DELETED","message":"deleted"}]""")
            } else null
        }

        val sync = runQueueSync(
            QueueSyncUpTarget("ExtId__c"),
            SyncOptions.optionsForSyncUp(listOf("Name", "ExtId__c"), MergeMode.OVERWRITE)
        )

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001U", "POST Account", "DELETE Account/001NEW"), client.requestLines())
        val body = client.requests[1].getRequestBodyAsJson()
        assertEquals(setOf("Name", "ExtId__c"), body.keys().asSequence().toSet())
        assertEquals("ext-9", body.getString("ExtId__c"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_given404OnUpdateRecreated_whenLaterCreateUsesOldServerIdAsExternalId_thenStillSentAsUpsert() {
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("Secret" to "no"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1"))
        manager.createLocal(ACCOUNTS, account("local_o").put("ExtId__c", "001U"))
        client.nextIds.add("001NEW")
        var first = true
        client.responder = {
            if (first && it.method == RestMethod.PATCH) {
                first = false
                Reply(404, """[{"errorCode":"ENTITY_IS_DELETED","message":"deleted"}]""")
            } else null
        }

        val sync = runQueueSync(
            QueueSyncUpTarget("ExtId__c"),
            SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE)
        )

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(RestMethod.PATCH, RestMethod.POST, RestMethod.PATCH), client.requests.map { it.method })
        assertTrue(client.requests[2].path.contains("ExtId__c"))
        // The upsert key stays the original value: the re-created record's id does not replace it
        assertTrue(client.requests[2].path.endsWith("ExtId__c/001U"))
    }

    @Test
    fun test_given404OnUpdate_whenEditAssignsExternalIdWhileInFlight_thenNotRecreatedWithTheNewKey() {
        insertCleanRecord(ACCOUNTS, "001W", "Account", mapOf("Secret" to "no"))
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "w1"))
        client.responder = { if (it.method == RestMethod.PATCH) Reply(404, NOT_FOUND) else null }
        var edited = false
        client.onRequest = {
            if (!edited && it.method == RestMethod.PATCH) {
                edited = true
                // A newer edit, queued while the update is in flight, gives the record an external id
                manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("ExtId__c", "NEWKEY"))
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"), SyncOptions.optionsForSyncUp(listOf("Name", "ExtId__c"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(client.requestLines().toString(), client.requestLines().none { it.startsWith("POST") })
        assertTrue(statuses().toString(), statuses().contains("PARKED"))
    }

    @Test
    fun test_given404OnEdit_whenLaterEditOfRecordReferencesParkedAccount_thenNotRecreatedAndNothingSent() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(CONTACTS, "003C", "Contact", mapOf("LastName" to "old", "AccountId" to "001X"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "u"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync() // the Account update is rejected and parked, in an earlier run
        client.requests.clear()
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("Description", "d"))
        // The later edit changes a field of the fieldlist and a reference that is not: it will be parked
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "renamed").put("AccountId", "001A"))
        client.responder = {
            when {
                it.path.endsWith("Account/001A") -> Reply(400, REJECTED)
                it.path.endsWith("Contact/003C") && it.method.name == "PATCH" -> Reply(404, NOT_FOUND)
                else -> null
            }
        }

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Description", "LastName"), MergeMode.OVERWRITE))

        assertEquals(client.requestLines().toString(), -1, client.requestLines().indexOf("POST Contact"))
        assertTrue(statuses().contains("PARKED"))
    }

    @Test
    fun test_given404OnUpdate_whenFieldlistHasModificationDate_thenRecreateBodyOmitsIt() {
        insertCleanRecord(ACCOUNTS, "001M", "Account", mapOf("LastModifiedDate" to "2026-01-01T00:00:00.000+0000"))
        manager.updateLocal(ACCOUNTS, "001M", JSONObject().put("Name", "m1"))
        client.nextIds.add("001NEW")
        client.responder = { if (it.method == RestMethod.PATCH) Reply(404, NOT_FOUND) else null }

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name", "LastModifiedDate"), MergeMode.OVERWRITE))

        val post = client.requests.first { it.method == RestMethod.POST }.getRequestBodyAsJson()
        assertEquals("m1", post.getString("Name"))
        assertFalse(post.has("LastModifiedDate"))
    }

    @Test
    fun test_given404OnUpdate_whenRowEvictedWhileInFlight_thenEditReportedNotLeftSilentlyPending() {
        insertCleanRecord(ACCOUNTS, "001V", "Account")
        manager.updateLocal(ACCOUNTS, "001V", JSONObject().put("Name", "v1"))
        client.responder = { if (it.method == RestMethod.PATCH) Reply(404, NOT_FOUND) else null }
        client.onRequest = {
            if (it.method == RestMethod.PATCH) store.delete(ACCOUNTS, findRecord(ACCOUNTS, "001V")!!.getLong(SmartStore.SOUP_ENTRY_ID))
        }

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE))

        assertTrue(client.requestLines().toString(), client.requestLines().none { it.startsWith("POST") })
        assertFalse(statuses().toString(), statuses().contains("PENDING"))
    }

    @Test
    fun test_given404OnUpdate_whenRecordSoupRemovedWhileInFlight_thenRecordLevelErrorAndSyncGoesOn() {
        insertCleanRecord(ACCOUNTS, "001S", "Account")
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "s1"))
        client.responder = { if (it.method == RestMethod.PATCH) Reply(404, NOT_FOUND) else null }
        client.onRequest = { if (it.method == RestMethod.PATCH) store.dropSoup(ACCOUNTS) }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(client.requestLines().toString(), client.requestLines().none { it.startsWith("POST") })
        assertFalse(statuses().toString(), statuses().contains("PENDING"))
    }

    @Test
    fun test_givenDeleteInFlight_whenSoupDroppedAndRecreatedWithOtherRecord_thenOtherRecordKept() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.deleteLocal(ACCOUNTS, "001R")
        client.onRequest = {
            if (it.method == RestMethod.DELETE) {
                // The app replaces the record soup: its first row takes the soup entry id of the deleted record
                store.dropSoup(ACCOUNTS)
                registerRecordSoup(ACCOUNTS)
                insertCleanRecord(ACCOUNTS, "001N", "Account")
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertNotNull(findRecord(ACCOUNTS, "001N"))
    }

    @Test
    fun test_givenRejectedUpsertAndRecordGone_whenEditAssignsItsExternalId_thenNoRecreateAndLaterEditWinsAfterRetry() {
        insertCleanRecord(ACCOUNTS, "001B", "Account", mapOf("Secret" to "no"))
        // U: a local upsert that will be rejected, its destination lookup answers 404 (nothing there yet)
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "older").put("ExtId__c", "X"))
        // Only assigns the external id of U to B: sent, B is gone (404): not re-created, parked behind U
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("ExtId__c", "X"))
        // Newer edit of B
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "newer"))
        client.responder = {
            when {
                it.method == RestMethod.GET -> Reply(404, NOT_FOUND)
                it.path.endsWith("Account/001B") -> Reply(404, NOT_FOUND)
                else -> Reply(400, REJECTED) // the upsert of U
            }
        }
        val options = SyncOptions.optionsForSyncUp(listOf("Name", "ExtId__c"), MergeMode.OVERWRITE)

        val first = runQueueSync(QueueSyncUpTarget("ExtId__c"), options)

        assertEquals(SyncState.Status.DONE, first.status)
        // Nothing re-creates B, the newer edit is not sent before U: everything stays queued (parked)
        assertTrue(client.requestLines().toString(), client.requestLines().none { it.startsWith("POST") })
        assertEquals(listOf("PARKED", "PARKED", "PARKED"), statuses())

        // U repaired and unparked: sent first, the edits of B follow in order, the newer one last
        client.requests.clear()
        client.responder = null
        unparkAll()
        val second = runQueueSync(QueueSyncUpTarget("ExtId__c"), options)

        assertEquals(SyncState.Status.DONE, second.status)
        val lines = client.requestLines()
        assertTrue(lines.toString(), lines[0].contains("ExtId__c/X"))
        assertEquals(lines.toString(), "newer", client.requests.last().getRequestBodyAsJson().getString("Name"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenLookupFailureAndMaxAttemptsOne_whenSyncUp_thenUpsertParkedAndSyncFails() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", "ext-1"))
        client.responder = { if (it.method == RestMethod.GET) throw IOException("offline") else Reply(400, REJECTED) }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c", maxAttempts = 1))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(listOf("PARKED", "PARKED"), statuses())
        assertEquals(1, queueEntries().getJSONObject(1).getInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenParkedRoot_whenRunEnds_thenNoPendingDependantRemains() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        insertCleanRecord(ACCOUNTS, "001S", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "s1"))
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Phone", "r2"))
        client.responder = { if (it.path.endsWith("001R") ) Reply(400, REJECTED) else Reply(500, "[]") }

        val sync = runQueueSync()

        // S fails with a transport error: the run ends, but the dependant of the parked root was parked with it
        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(listOf("PARKED", "PENDING", "PARKED"), statuses())
    }

    // endregion

    // region Target JSON (criteria 14, 16g, 16h)

    @Test
    fun test_givenTarget_whenAsJsonAndBack_thenOptionsKept() {
        val target = QueueSyncUpTarget("ExtId__c", onPermanentError = PermanentErrorPolicy.STOP, maxAttempts = 3)

        val copy = QueueSyncUpTarget(target.asJSON())

        assertEquals(PermanentErrorPolicy.STOP, copy.onPermanentError)
        assertEquals(3, copy.maxAttempts)
    }

    @Test
    fun test_givenJsonWithoutOptions_whenParsed_thenDefaults() {
        val json = QueueSyncUpTarget().asJSON()
        json.remove("onPermanentError")
        json.remove("maxAttempts")

        val target = QueueSyncUpTarget(json)

        assertEquals(PermanentErrorPolicy.PARK, target.onPermanentError)
        assertEquals(0, target.maxAttempts)
    }

    @Test
    fun test_givenInvalidOptionsInJson_whenParsed_thenDefaults() {
        for (bad in listOf<Any>("nope", -1, 1.5, "3", true, Long.MAX_VALUE)) {
            val json = QueueSyncUpTarget().asJSON().put("maxAttempts", bad).put("onPermanentError", "BOGUS")

            val target = QueueSyncUpTarget(json)

            assertEquals(PermanentErrorPolicy.PARK, target.onPermanentError)
            assertEquals("maxAttempts $bad", 0, target.maxAttempts)
        }
    }

    @Test
    fun test_givenMaxAttemptsAsIntAndLong_whenParsed_thenKept() {
        assertEquals(4, QueueSyncUpTarget(QueueSyncUpTarget().asJSON().put("maxAttempts", 4)).maxAttempts)
        assertEquals(4, QueueSyncUpTarget(QueueSyncUpTarget().asJSON().put("maxAttempts", 4L)).maxAttempts)
        assertEquals(3, QueueSyncUpTarget(QueueSyncUpTarget().asJSON().put("maxAttempts", 3.0)).maxAttempts)
    }

    @Test
    fun test_givenNegativeMaxAttempts_whenConstructed_thenRejected() {
        try {
            QueueSyncUpTarget(maxAttempts = -1)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun test_givenNamedSync_whenReSyncById_andByName_thenOptionsKept() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        client.responder = { Reply(400, REJECTED) }
        val target = QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP, maxAttempts = 5)
        val options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.LEAVE_IF_CHANGED)
        val sync = runQueueSync(target, options, "queueSync")

        val byId = runResync(sync)
        assertEquals(SyncState.Status.FAILED, byId.status)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.reSync("queueSync", callbacks)
        val byName = waitTerminal(callbacks, sync.id)

        assertEquals(SyncState.Status.FAILED, byName.status)
        val reloaded = manager.getSyncStatus("queueSync")!!
        val reloadedTarget = reloaded.target as QueueSyncUpTarget
        assertEquals(PermanentErrorPolicy.STOP, reloadedTarget.onPermanentError)
        assertEquals(5, reloadedTarget.maxAttempts)
        assertEquals(MergeMode.LEAVE_IF_CHANGED, reloaded.mergeMode)
        assertEquals(listOf("Name"), reloaded.options.fieldlist)
    }

    // endregion

    // region Dependants details (criteria 16a-16d)

    @Test
    fun test_givenParkedCreate_whenLocalIdDelete_thenNeverParkedAndEverythingRemoved() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        assertEquals(listOf("PARKED"), statuses())
        client.requests.clear()
        client.responder = null
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Phone", "p"))
        manager.deleteLocal(ACCOUNTS, "local_1")

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.size)
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_1"))
    }

    @Test
    fun test_givenSameServerIdInTwoSoups_whenFirstRejected_thenEntryOfOtherSoupParked() {
        insertCleanRecord(ACCOUNTS, "001Z", "Account")
        insertCleanRecord(CONTACTS, "001Z", "Account")
        manager.updateLocal(ACCOUNTS, "001Z", JSONObject().put("Name", "a"))
        manager.updateLocal(CONTACTS, "001Z", JSONObject().put("Name", "b"))
        client.responder = { Reply(400, REJECTED) }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, client.requests.size)
        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenParkedEntry_whenNewEntryReferencesRecord_thenParkedWhenReached() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        client.requests.clear()
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_p"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.size)
        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenLaterEntryParkedAsDependant_whenEarlierIndependentEditOfItsRecord_thenEarlierEditStillSent() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1"))
        // Refers to A: parked with A's rejected edit, but only what comes after it must wait for it
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("AccountId", "001A"))
        client.responder = { if (it.path.endsWith("Account/001A")) Reply(400, REJECTED) else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/001B"), client.requestLines())
        assertEquals(listOf("PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenDependantParkedUpfrontAndItsRecordRemappedByEarlierUpsert_whenEditOfServerRecordInOtherSoup_thenEditWaits() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        // The server record the upsert will land on, with a row of its own in another soup
        insertCleanRecord(ACCOUNTS, "003C", "Contact")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1")) // rejected
        manager.createLocal(CONTACTS, contact("local_l").put("ExtId__c", "x1")) // independent upsert, lands on 003C
        manager.updateLocal(CONTACTS, "local_l", JSONObject().put("AccountId", "001A")) // older edit: parked upfront
        manager.updateLocal(ACCOUNTS, "003C", JSONObject().put("Name", "newer")) // newer edit of 003C, other soup
        client.responder = {
            when {
                it.path.endsWith("Account/001A") -> Reply(400, REJECTED)
                it.method == RestMethod.PATCH -> Reply(204, "")
                it.method == RestMethod.GET -> Reply(200, """{"Id":"003C","attributes":{}}""")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        // The newer edit must not go before the older one that waits for the rejected edit
        assertTrue(client.requestLines().toString(), client.requestLines().none { it == "PATCH Contact/003C" })
        assertEquals(listOf("PARKED", "PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenTwoRootsEachParkingADependant_whenUpsertLandsOnRecordOfSecondRootsDependant_thenUpsertWaits() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        insertCleanRecord(CONTACTS, "003C", "Contact")
        insertCleanRecord(CONTACTS, "003D", "Contact")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1")) // root 1, rejected
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1")) // root 2, rejected
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "001B")) // parked by root 2
        manager.createLocal(CONTACTS, contact("local_u").put("ExtId__c", "x1")) // upsert, lands on 003C
        manager.updateLocal(CONTACTS, "003D", JSONObject().put("AccountId", "001A")) // parked by root 1, queued after the upsert
        client.responder = {
            when {
                it.path.endsWith("Account/001A") || it.path.endsWith("Account/001B") -> Reply(400, REJECTED)
                it.method == RestMethod.PATCH -> Reply(204, "")
                it.method == RestMethod.GET -> Reply(200, """{"Id":"003C","attributes":{}}""")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        // The upsert (newer than the edit of 003C that waits for root 2) must not overtake it
        assertTrue(client.requestLines().toString(), client.requestLines().none { it == "PATCH Contact/ExtId__c/x1" })
        assertEquals(listOf("PARKED", "PARKED", "PARKED", "PARKED", "PARKED"), statuses())
    }

    @Test
    fun test_givenUnparkedCreateRoot_whenDependantsParked_thenRemappedOnSuccess() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_p"))
        client.responder = { Reply(400, REJECTED) }
        runQueueSync()
        assertEquals(listOf("PARKED", "PARKED"), statuses())
        client.requests.clear()
        client.responder = null
        client.nextIds.add("001NEW")
        unparkAll()

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "POST Contact"), client.requestLines())
        assertEquals("001NEW", client.requests[1].getRequestBodyAsJson().getString("AccountId"))
    }

    // endregion

    // region SyncQueue.unpark / parkedEntries

    @Test
    fun test_givenParkedEntries_whenUnparked_thenPending() {
        insertCleanRecord(ACCOUNTS, "001R", "Account")
        manager.updateLocal(ACCOUNTS, "001R", JSONObject().put("Name", "r1"))
        SyncQueue.park(store, queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getLong(SmartStore.SOUP_ENTRY_ID) } })
        assertEquals(1, SyncQueue.parkedEntries(store).size)
        assertEquals(0, SyncQueue.pendingEntryIds(store).size)

        unparkAll()

        assertEquals(0, SyncQueue.parkedEntries(store).size)
        assertEquals(1, SyncQueue.pendingEntryIds(store).size)
    }

    // endregion

    // region Helpers

    private fun unparkAll() {
        SyncQueue.unpark(store, SyncQueue.parkedEntries(store).map { it.getLong(SmartStore.SOUP_ENTRY_ID) })
    }

    private fun statuses(): List<String> = queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getString(SyncQueue.STATUS) } }

    private fun runQueueSync(
        target: QueueSyncUpTarget = QueueSyncUpTarget(),
        options: SyncOptions = SyncOptions.optionsForSyncUp(emptyList()),
        name: String? = null,
    ): SyncState {
        val sync = manager.createSyncUp(target as SyncUpTarget, options, SyncQueue.QUEUE_SOUP, name)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        return waitTerminal(callbacks, sync.id)
    }

    private fun runResync(sync: SyncState): SyncState {
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.reSync(sync.id, callbacks)
        return waitTerminal(callbacks, sync.id)
    }

    private fun waitTerminal(callbacks: SyncUpdateCallbackQueue, id: Long): SyncState {
        while (true) {
            val state = callbacks.getNextSyncUpdate(id)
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
        private const val DB_NAME = "queueErrorPolicyTestDb"
        private const val ACCOUNTS = "accounts"
        private const val CONTACTS = "contacts"
        private const val REJECTED = """[{"errorCode":"INVALID_FIELD","message":"bad value"}]"""
        private const val NOT_FOUND = """[{"errorCode":"NOT_FOUND","message":"The requested resource does not exist"}]"""
    }

    // endregion
}
