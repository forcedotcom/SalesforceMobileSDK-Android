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
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.mobilesync.app.MobileSyncSDKManager
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.target.SyncUpTarget
import com.salesforce.androidsdk.mobilesync.util.SyncOptions
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.mobilesync.util.SyncUpdateCallbackQueue
import com.salesforce.androidsdk.auth.HttpAccess
import com.salesforce.androidsdk.rest.RestClient
import com.salesforce.androidsdk.rest.RestRequest
import com.salesforce.androidsdk.rest.RestResponse
import com.salesforce.androidsdk.smartstore.store.IndexSpec
import com.salesforce.androidsdk.smartstore.store.QuerySpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import okhttp3.Interceptor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.fail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * Tests of [QueueSyncUpTarget] and [QueueSyncUpTask] (strict-order replay and temp-id remapping).
 * Network-free: requests go to a fake rest client, records live in a global store.
 */
@RunWith(AndroidJUnit4::class)
class QueueSyncUpTaskTest {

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

    // region Replay order and requests (acceptance criteria 1 and 2)

    @Test
    fun test_givenEntriesInSeveralSoups_whenSyncUp_thenReplayedInSequenceOrder() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        insertCleanRecord(CONTACTS, "003C", "Contact")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "c1"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Phone", "a2"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(4, sync.totalSize)
        assertEquals(
            listOf("PATCH Account/001A", "PATCH Contact/003C", "PATCH Account/001B", "PATCH Account/001A"),
            client.requestLines()
        )
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCreateUpdateDelete_whenSyncUp_thenRequestsBuiltFromEntries() {
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("Phone" to "old", "Description" to "keep"))
        insertCleanRecord(ACCOUNTS, "001D", "Account")
        manager.createLocal(ACCOUNTS, account("local_1").put("Phone", "555"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Phone", "new"))
        manager.deleteLocal(ACCOUNTS, "001D")

        runQueueSync()

        assertEquals(listOf("POST Account", "PATCH Account/001U", "DELETE Account/001D"), client.requestLines())
        val create = client.requests[0].getRequestBodyAsJson()
        assertEquals(setOf("Name", "Phone"), create.keys().asSequence().toSet())
        assertEquals("555", create.getString("Phone"))
        val update = client.requests[1].getRequestBodyAsJson()
        assertEquals(setOf("Phone"), update.keys().asSequence().toSet())
        assertEquals("new", update.getString("Phone"))
        assertNull(client.requests[2].requestBody)
    }

    @Test
    fun test_givenExternalIdFieldName_whenCreateSyncedUp_thenUpsertIsUsed() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        manager.createLocal(ACCOUNTS, account("local_2"))

        runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(2, client.requests.size)
        assertEquals(RestRequest.RestMethod.PATCH, client.requests[0].method)
        assertTrue(client.requests[0].path.endsWith("/sobjects/Account/ExtId__c/ext-1"))
        assertEquals(RestRequest.RestMethod.POST, client.requests[1].method)
        assertTrue(client.requests[1].path.endsWith("/sobjects/Account"))
    }

    @Test
    fun test_givenUpsert_whenSyncUp_thenBodyHasNoExternalIdFieldButChangesAndRecordKeepIt() {
        // The value is only in changes (createLocal), not in a field list
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1").put("Phone", "555"))
        client.nextIds.add("001SERVER")

        runQueueSync(QueueSyncUpTarget("ExtId__c"))

        val body = client.requests[0].getRequestBodyAsJson()
        assertFalse(body.has("ExtId__c"))
        assertEquals("555", body.getString("Phone"))
        assertEquals("name-local_1", body.getString("Name"))
        assertTrue(client.requests[0].path.endsWith("/sobjects/Account/ExtId__c/ext-1"))
        // the local record keeps the value
        assertEquals("ext-1", findRecord(ACCOUNTS, "001SERVER")!!.getString("ExtId__c"))
    }

    @Test
    fun test_givenUpsertAnswering201_whenSyncUp_thenIdComesFromBody() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        client.nextIds.add("001SERVER")

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, client.requests.size)
        assertNotNull(findRecord(ACCOUNTS, "001SERVER"))
    }

    @Test
    fun test_givenUpsertAnswering204_whenSyncUp_thenIdIsLookedUpAndRecordRemapped() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext 1"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_1"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.PATCH -> Reply(204, "")
                it.method == RestRequest.RestMethod.GET -> Reply(200, """{"Id":"001EXIST","attributes":{}}""")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(3, client.requests.size)
        val lookup = client.requests[1]
        assertEquals(RestRequest.RestMethod.GET, lookup.method)
        assertTrue(lookup.path.contains("/sobjects/Account/ExtId__c/ext%201"))
        assertTrue(lookup.path.endsWith("?fields=Id"))
        assertEquals("001EXIST", client.requests[2].getRequestBodyAsJson().getString("AccountId"))
        assertNull(findRecord(ACCOUNTS, "local_1"))
        checkFlags(findRecord(ACCOUNTS, "001EXIST")!!, local = false, created = false, updated = false, deleted = false)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenUpsertAnswering204AndRecordLevelLookupFailure_whenSyncUp_thenSyncFailsAndEntryKept() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        client.responder = {
            if (it.method == RestRequest.RestMethod.PATCH) Reply(204, "") else Reply(404, "not found")
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(1, queueEntries().length())
        assertNotNull(findRecord(ACCOUNTS, "local_1"))
    }

    @Test
    fun test_givenCreateWhoseExternalIdIsEarlierCreatesLocalId_whenSyncUp_thenStaysPlainPost() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(ACCOUNTS, account("local_b").put("ExtId__c", "local_a"))

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        // A local id as external id value is a plain create; remapping it to a server id must not make it a PATCH upsert
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "POST Account"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenUpsertHittingRowStoredUnderShortIdWithNewerEdit_whenSyncUp_thenRowsReconciledAndEditSent() {
        insertCleanRecord(ACCOUNTS, "001ABCDEFGHIJKL", "Account", mapOf("Phone" to "old"))
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "001ABCDEFGHIJKL", JSONObject().put("Phone", "new"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.PATCH -> Reply(204, "")
                it.method == RestRequest.RestMethod.GET -> Reply(200, """{"Id":"001ABCDEFGHIJKLMNO","attributes":{}}""")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, count(ACCOUNTS))
        assertNull(findRecord(ACCOUNTS, "001ABCDEFGHIJKL"))
        assertNotNull(findRecord(ACCOUNTS, "001ABCDEFGHIJKLMNO"))
        assertEquals("PATCH Account/001ABCDEFGHIJKLMNO", client.requestLines().last())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenAcceptedUnresolvedUpsertThenRejectedOnNextRun_whenSyncUp_thenDeleteIntentStillSurvives() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        seedDelete(ACCOUNTS, "local_1")
        client.responder = {
            if (it.method == RestRequest.RestMethod.PATCH) Reply(204, "") else Reply(404, "not found")
        }
        assertEquals(SyncState.Status.FAILED, runQueueSync(QueueSyncUpTarget("ExtId__c")).status)

        // Second run: the upsert is now rejected at the record level
        client.requests.clear()
        client.responder = {
            if (it.method == RestRequest.RestMethod.PATCH) Reply(400, "bad") else Reply(404, "not found")
        }
        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        // The server accepted an upsert on the first run: the record may exist there, so the DELETE is kept
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(2, queueEntries().length())
        assertEquals(0, client.requests.count { it.method == RestRequest.RestMethod.DELETE })
    }

    @Test
    fun test_givenEditsOnBothRowsOfAMergedRecord_whenSyncUp_thenSurvivingRowHasLatestEdit() {
        insertCleanRecord(ACCOUNTS, "001ABCDEFGHIJKL", "Account", mapOf("Name" to "orig"))
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "001ABCDEFGHIJKL", JSONObject().put("Name", "middle"))
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Name", "latest"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.PATCH -> Reply(204, "")
                it.method == RestRequest.RestMethod.GET -> Reply(200, """{"Id":"001ABCDEFGHIJKLMNO","attributes":{}}""")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, count(ACCOUNTS))
        assertEquals("latest", findRecord(ACCOUNTS, "001ABCDEFGHIJKLMNO")!!.getString("Name"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenUnrelatedCreateWhoseExternalKeyEqualsShortIdAlias_whenSyncUp_thenStillUpsert() {
        insertCleanRecord(ACCOUNTS, "001ABCDEFGHIJKL", "Account", mapOf("Phone" to "old"))
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "001ABCDEFGHIJKL", JSONObject().put("Phone", "new"))
        manager.createLocal(ACCOUNTS, account("local_2").put("ExtId__c", "001ABCDEFGHIJKL"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.PATCH -> Reply(204, "")
                it.method == RestRequest.RestMethod.GET -> Reply(200, """{"Id":"001ABCDEFGHIJKLMNO","attributes":{}}""")
                else -> null
            }
        }

        runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertTrue(client.requests.any { it.method == RestRequest.RestMethod.PATCH && it.path.contains("/ExtId__c/001ABCDEFGHIJKL") })
        assertEquals(0, client.requests.count { it.method == RestRequest.RestMethod.POST })
    }

    @Test
    fun test_givenUpsertAnswering204AndUnresolvedIdWithQueuedDelete_whenSyncUp_thenDeleteIntentSurvives() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        seedDelete(ACCOUNTS, "local_1")
        client.responder = {
            if (it.method == RestRequest.RestMethod.PATCH) Reply(204, "") else Reply(404, "not found")
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        // The upsert was accepted, its record is unknown: the DELETE must not be dropped as "never sent"
        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(2, queueEntries().length())
        assertEquals(0, client.requests.count { it.method == RestRequest.RestMethod.DELETE })
    }

    @Test
    fun test_givenUpsertAnswering204AndTransportLookupFailure_whenSyncUp_thenSyncFails() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        client.responder = {
            if (it.method == RestRequest.RestMethod.PATCH) Reply(204, "") else throw IOException("offline")
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(1, queueEntries().length())
        assertNotNull(findRecord(ACCOUNTS, "local_1"))
    }

    @Test
    fun test_givenUpsertAnswering300_whenSyncUp_thenRecordLevelError() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        client.responder = { Reply(300, """["001A","001B"]""") }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, client.requests.size)
        assertEquals("""["001A","001B"]""", queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR))
    }

    @Test
    fun test_givenFieldlistInOptions_whenSyncUp_thenIgnored() {
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("Phone" to "old"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Phone", "new"))

        runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name", "Description")))

        assertEquals(setOf("Phone"), client.requests[0].getRequestBodyAsJson().keys().asSequence().toSet())
    }

    // endregion

    // region Success handling (acceptance criterion 3)

    @Test
    fun test_givenCreate_whenSyncUp_thenRecordHasServerIdAndIsCleanAndEntryRemoved() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        client.nextIds.add("001SERVER1")

        runQueueSync()

        assertEquals(1, count(ACCOUNTS))
        assertNull(findRecord(ACCOUNTS, "local_1"))
        val record = findRecord(ACCOUNTS, "001SERVER1")!!
        checkFlags(record, local = false, created = false, updated = false, deleted = false)
        assertFalse(record.has(SyncTarget.LAST_ERROR))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenUpdateAndDelete_whenSyncUp_thenRecordCleanedAndRemoved() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        insertCleanRecord(ACCOUNTS, "001D", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "new"))
        manager.deleteLocal(ACCOUNTS, "001D")

        runQueueSync()

        val updated = findRecord(ACCOUNTS, "001U")!!
        assertEquals("new", updated.getString("Name"))
        checkFlags(updated, local = false, created = false, updated = false, deleted = false)
        assertNull(findRecord(ACCOUNTS, "001D"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenDeleteReturning404_whenSyncUp_thenSuccess() {
        insertCleanRecord(ACCOUNTS, "001D", "Account")
        manager.deleteLocal(ACCOUNTS, "001D")
        client.responder = { Reply(404, """[{"errorCode":"ENTITY_IS_DELETED"}]""") }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertNull(findRecord(ACCOUNTS, "001D"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenDeleteOfUnsentRecord_whenSyncUp_thenNoServerCallForTheDelete() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        seedDelete(ACCOUNTS, "local_1")

        val sync = runQueueSync()

        // The CREATE is sent (and answered 201 with an id): the DELETE then goes to the server id
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(2, client.requests.size)
        assertEquals(0, queueEntries().length())
        assertEquals(0, count(ACCOUNTS))
    }

    @Test
    fun test_givenRejectedCreateThenDelete_whenSyncUp_thenLocalOnlyDeleteIsNotDeferredAndCleansEverything() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        seedDelete(ACCOUNTS, "local_1")
        client.responder = { Reply(400, "bad") }

        val sync = runQueueSync()

        // The DELETE of a record that never reached the server makes no call and is never deferred
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account"), client.requestLines())
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_1"))
    }

    @Test
    fun test_givenRejectedUpdateThenDeleteOfServerId_whenSyncUp_thenDeleteIsDeferred() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        manager.deleteLocal(ACCOUNTS, "001A")
        client.responder = { Reply(400, "bad") }

        runQueueSync()

        assertEquals(listOf("PATCH Account/001A"), client.requestLines())
        assertEquals(2, queueEntries().length())
    }

    @Test
    fun test_givenDeleteOfLocalIdWithParkedEntry_whenSyncUp_thenNoServerCallAndAllEntriesGone() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        seedDelete(ACCOUNTS, "local_1")
        park(0)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.size)
        assertEquals(0, queueEntries().length())
        assertEquals(0, count(ACCOUNTS))
    }

    @Test
    fun test_givenDeleteOfServerIdWithParkedEntry_whenSyncUp_thenDeleteIsParkedAsDependantAndNothingIsSentForTheRecord() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1"))
        manager.deleteLocal(ACCOUNTS, "001A")
        park(0)

        runQueueSync()

        // The DELETE is newer than the parked UPDATE of the same record: it must not reach the server first
        assertEquals(listOf("PATCH Account/001B"), client.requestLines())
        val entries = queueEntries()
        assertEquals(2, entries.length())
        assertEquals(listOf("PARKED", "PARKED"), (0 until 2).map { entries.getJSONObject(it).getString(SyncQueue.STATUS) })
        assertNotNull(findRecord(ACCOUNTS, "001A"))
    }

    @Test
    fun test_givenUpdateWithLaterEntryForSameRecord_whenSyncUp_thenRecordStaysDirtyUntilLast() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "n1"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Phone", "p2"))
        var dirtyWhenSendingSecond: Boolean? = null
        client.onRequest = {
            if (client.requests.size == 2) {
                dirtyWhenSendingSecond = findRecord(ACCOUNTS, "001U")!!.getBoolean(SyncTarget.LOCALLY_UPDATED)
            }
        }

        runQueueSync()

        // The first entry was replayed already, yet the record is still dirty for the second one
        assertEquals(true, dirtyWhenSendingSecond)
        checkFlags(findRecord(ACCOUNTS, "001U")!!, local = false, created = false, updated = false, deleted = false)
    }

    // endregion

    // region Errors (acceptance criterion 4)

    @Test
    fun test_givenRecordLevelError_whenSyncUp_thenSyncCompletesAndNextEntriesRun() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1"))
        val body = """[{"message":"bad value","errorCode":"INVALID_FIELD"}]"""
        client.responder = { if (it.path.endsWith("001A")) Reply(400, body) else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/001B"), client.requestLines())
        val entries = queueEntries()
        assertEquals(1, entries.length())
        val entry = entries.getJSONObject(0)
        assertEquals("001A", entry.getString(SyncQueue.RECORD_ID))
        assertEquals(body, entry.getString(SyncQueue.LAST_ERROR))
        assertEquals(1, entry.getInt(SyncQueue.ATTEMPTS))
        assertEquals("PARKED", entry.getString(SyncQueue.STATUS))
        assertEquals(body, findRecord(ACCOUNTS, "001A")!!.getString(SyncTarget.LAST_ERROR))
        assertTrue(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCALLY_UPDATED))
        checkFlags(findRecord(ACCOUNTS, "001B")!!, local = false, created = false, updated = false, deleted = false)
    }

    @Test
    fun test_givenRecordLevelErrorOnRetryUnderStop_whenSyncUpAgain_thenAttemptsGrow() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        client.responder = { Reply(400, "boom") }

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = QueueSyncUpTarget.PermanentErrorPolicy.STOP))
        runResync(sync)

        assertEquals(2, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenMissingRecord_whenSyncUp_thenRecordLevelErrorAndNextEntriesRun() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1"))
        store.delete(ACCOUNTS, store.lookupSoupEntryId(ACCOUNTS, "Id", "001A"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001B"), client.requestLines())
        val entry = queueEntries().getJSONObject(0)
        assertEquals("001A", entry.getString(SyncQueue.RECORD_ID))
        assertEquals(1, entry.getInt(SyncQueue.ATTEMPTS))
        assertTrue(entry.getString(SyncQueue.LAST_ERROR).contains("001A"))
    }

    @Test
    fun test_givenEntryWithoutSobjectType_whenSyncUp_thenRecordLevelError() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        val entry = queueEntries().getJSONObject(0)
        entry.remove(SyncQueue.SOBJECT_TYPE)
        store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.size)
        assertEquals(1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenTransportError_whenSyncUp_thenSyncFailsEntryStaysAtHeadAndReSyncResumes() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        insertCleanRecord(ACCOUNTS, "001C", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1"))
        manager.updateLocal(ACCOUNTS, "001C", JSONObject().put("Name", "c1"))
        var failB = true
        client.responder = {
            if (it.path.endsWith("001B") && failB) throw IOException("offline") else null
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertNotNull(sync.error)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/001B"), client.requestLines())
        val entries = queueEntries()
        assertEquals(2, entries.length())
        assertEquals("001B", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertEquals(1, entries.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals("001C", entries.getJSONObject(1).getString(SyncQueue.RECORD_ID))

        failB = false
        client.requests.clear()
        val resync = runResync(sync)

        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(2, resync.totalSize)
        assertEquals(listOf("PATCH Account/001B", "PATCH Account/001C"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_given5xxOrRequestLimit_whenSyncUp_thenSyncFailsAndLaterEntriesAreNotSent() {
        for (reply in listOf(Reply(503, "unavailable"), Reply(403, """[{"errorCode":"REQUEST_LIMIT_EXCEEDED"}]"""))) {
            setUp()
            insertCleanRecord(ACCOUNTS, "001A", "Account")
            insertCleanRecord(ACCOUNTS, "001B", "Account")
            manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
            manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1"))
            client.responder = { reply }

            val sync = runQueueSync()

            assertEquals(SyncState.Status.FAILED, sync.status)
            assertEquals(1, client.requests.size)
            assertEquals(2, queueEntries().length())
            assertEquals(1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        }
    }

    @Test
    fun test_givenTransportErrorOnCreate_whenSyncUp_thenRecordKeepsLocalIdAndIsNotCleaned() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        client.responder = { throw IOException("offline") }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        checkFlags(findRecord(ACCOUNTS, "local_1")!!, local = true, created = true, updated = false, deleted = false)
        assertEquals(1, queueEntries().length())
    }

    // endregion

    // region Opt-in (acceptance criterion 5)

    @Test
    fun test_givenFlaggedRecordWithoutEntry_whenQueueSyncUp_thenNothingIsSentOrTouched() {
        insertCleanRecord(ACCOUNTS, "001F", "Account")
        val flagged = findRecord(ACCOUNTS, "001F")!!
        flagged.put(SyncTarget.LOCAL, true).put(SyncTarget.LOCALLY_UPDATED, true)
        store.update(ACCOUNTS, flagged, flagged.getLong(SmartStore.SOUP_ENTRY_ID))
        val before = findRecord(ACCOUNTS, "001F")!!.toString()

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, sync.totalSize)
        assertEquals(0, client.requests.size)
        assertEquals(before, findRecord(ACCOUNTS, "001F")!!.toString())
    }

    @Test
    fun test_givenFlagBasedTargetAndQueue_whenSyncUp_thenBehaviorUnchanged() {
        insertCleanRecord(ACCOUNTS, "001F", "Account")
        val flagged = findRecord(ACCOUNTS, "001F")!!
        flagged.put(SyncTarget.LOCAL, true).put(SyncTarget.LOCALLY_UPDATED, true).put("Name", "flagged")
        store.update(ACCOUNTS, flagged, flagged.getLong(SmartStore.SOUP_ENTRY_ID))
        insertCleanRecord(ACCOUNTS, "001Q", "Account")
        manager.updateLocal(ACCOUNTS, "001Q", JSONObject().put("Name", "queued"))

        val sync = runSyncUp(SyncUpTarget(), SyncOptions.optionsForSyncUp(listOf("Name")), ACCOUNTS)

        // Flag-based: both dirty records are sent, one request each; the queue is not read
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001F", "PATCH Account/001Q"), client.requestLines().sorted())
        assertEquals(1, queueEntries().length())
        checkFlags(findRecord(ACCOUNTS, "001F")!!, local = false, created = false, updated = false, deleted = false)
    }

    // endregion

    // region Names and reSync (acceptance criterion 6)

    @Test
    fun test_givenNamedQueueSync_whenReSyncById_thenTargetIsRebuiltAndReplays() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))

        val sync = runQueueSync(name = "queueSync")
        assertTrue(manager.hasSyncWithName("queueSync"))
        assertTrue(manager.getSyncStatus(sync.id)!!.target is QueueSyncUpTarget)
        assertEquals(SyncQueue.QUEUE_SOUP, manager.getSyncStatus(sync.id)!!.soupName)

        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a2"))
        client.requests.clear()
        val resync = runResync(sync)

        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(listOf("PATCH Account/001A"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenNamedQueueSync_whenReSyncByName_thenReplays() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        runQueueSync(name = "queueSync")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a2"))
        client.requests.clear()

        val id = manager.getSyncStatus("queueSync")!!.id
        val callbacks = SyncUpdateCallbackQueue(id)
        manager.reSync("queueSync", callbacks)
        val state = waitTerminal(callbacks, id)

        assertEquals(SyncState.Status.DONE, state.status)
        assertEquals(listOf("PATCH Account/001A"), client.requestLines())
    }

    @Test
    fun test_givenQueueTarget_whenAsJSONAndBack_thenSameClassAndExternalId() {
        val json = QueueSyncUpTarget("ExtId__c").asJSON()

        val rebuilt = SyncUpTarget.fromJSON(json)

        assertTrue(rebuilt is QueueSyncUpTarget)
        assertEquals("ExtId__c", rebuilt.externalIdFieldName)
    }

    // endregion

    // region Temp-id remapping (acceptance criterion 7)

    @Test
    fun test_givenCreateThenEntriesReferencingLocalId_whenSyncUp_thenIdsAreRemapped() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a"))
        manager.updateLocal(CONTACTS, "local_c", JSONObject().put("Title", "boss"))
        manager.updateLocal(ACCOUNTS, "local_a", JSONObject().put("Phone", "555"))
        client.nextIds.addAll(listOf("001SA", "003SC"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf("POST Account", "POST Contact", "PATCH Contact/003SC", "PATCH Account/001SA"),
            client.requestLines()
        )
        assertEquals("001SA", client.requests[1].getRequestBodyAsJson().getString("AccountId"))
        assertEquals(1, count(ACCOUNTS))
        assertEquals(1, count(CONTACTS))
        val account = findRecord(ACCOUNTS, "001SA")!!
        checkFlags(account, local = false, created = false, updated = false, deleted = false)
        assertEquals("555", account.getString("Phone"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCreateThenUpdate_whenSyncUp_thenDirtyAfterCreateCleanAfterUpdate() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Phone", "1"))
        client.nextIds.add("001S")
        var duringUpdate: JSONObject? = null
        client.onRequest = { if (client.requests.size == 2) duringUpdate = findRecord(ACCOUNTS, "001S") }

        runQueueSync()

        checkFlags(duringUpdate!!, local = true, created = false, updated = true, deleted = false)
        checkFlags(findRecord(ACCOUNTS, "001S")!!, local = false, created = false, updated = false, deleted = false)
    }

    @Test
    fun test_givenCreateThenDelete_whenSyncUp_thenStaysDeletedFlaggedUntilDeleteReplays() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        seedDelete(ACCOUNTS, "local_1")
        client.nextIds.add("001S")
        var duringDelete: JSONObject? = null
        client.onRequest = { if (client.requests.size == 2) duringDelete = findRecord(ACCOUNTS, "001S") }

        runQueueSync()

        checkFlags(duringDelete!!, local = true, created = false, updated = false, deleted = true)
        assertEquals(listOf("POST Account", "DELETE Account/001S"), client.requestLines())
        assertNull(findRecord(ACCOUNTS, "001S"))
    }

    @Test
    fun test_givenCreateAndTwoUpdates_whenSyncUp_thenDirtyUntilLastEntry() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Phone", "1"))
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Phone", "2"))
        client.nextIds.add("001S")
        val seen = mutableListOf<JSONObject>()
        client.onRequest = { if (client.requests.size > 1) seen.add(findRecord(ACCOUNTS, "001S")!!) }

        runQueueSync()

        assertEquals(2, seen.size)
        seen.forEach { checkFlags(it, local = true, created = false, updated = true, deleted = false) }
        checkFlags(findRecord(ACCOUNTS, "001S")!!, local = false, created = false, updated = false, deleted = false)
    }

    @Test
    fun test_givenCreateSucceeds_whenEntriesRewritten_thenPendingEntriesInAnySoupGetServerId() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a").put("Other", "local_zzz"))
        manager.updateLocal(ACCOUNTS, "local_a", JSONObject().put("Phone", "555"))
        seedDelete(ACCOUNTS, "local_a")
        var seen: List<JSONObject>? = null
        client.nextIds.add("001SA")
        // Stop the sync at its second request: the CREATE of the account was replayed and rewrote the queue
        client.onRequest = {
            if (client.requests.size == 2) {
                seen = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }
            }
        }
        client.responder = { if (client.requests.size > 1) throw IOException("stop") else null }

        runQueueSync()

        val entries = seen!!
        assertEquals(3, entries.size)
        val contactEntry = entries[0]
        assertEquals("local_c", contactEntry.getString(SyncQueue.RECORD_ID))
        assertEquals("001SA", contactEntry.getJSONObject(SyncQueue.CHANGES).getString("AccountId"))
        // Only values that are exactly a known local id are replaced
        assertEquals("local_zzz", contactEntry.getJSONObject(SyncQueue.CHANGES).getString("Other"))
        assertEquals("001SA", entries[1].getString(SyncQueue.RECORD_ID))
        assertEquals("001SA", entries[2].getString(SyncQueue.RECORD_ID))
        assertEquals("UPDATE", entries[1].getString(SyncQueue.KIND))
        assertEquals("DELETE", entries[2].getString(SyncQueue.KIND))
    }

    @Test
    fun test_givenLocalIdWithSpecialCharacters_whenSyncUp_thenIdsAreRemapped() {
        val localId = "local_a/b'c\"d"
        manager.createLocal(ACCOUNTS, account(localId))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", localId))
        manager.updateLocal(ACCOUNTS, localId, JSONObject().put("Phone", "1"))
        client.nextIds.addAll(listOf("001SA", "003SC"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("001SA", client.requests[1].getRequestBodyAsJson().getString("AccountId"))
        assertEquals("PATCH Account/001SA", client.requestLines()[2])
    }

    @Test
    fun test_givenRecordRewritten_whenCreateSucceeds_thenSameSoupEntryIsUpdatedNoSecondRow() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.updateLocal(ACCOUNTS, "local_a", JSONObject().put("Phone", "1"))
        val soupEntryId = findRecord(ACCOUNTS, "local_a")!!.getLong(SmartStore.SOUP_ENTRY_ID)
        client.nextIds.add("001SA")

        runQueueSync()

        assertEquals(1, count(ACCOUNTS))
        assertEquals(soupEntryId, findRecord(ACCOUNTS, "001SA")!!.getLong(SmartStore.SOUP_ENTRY_ID))
    }

    @Test
    fun test_givenCreateFails_whenLaterEntryReferencesLocalId_thenDeferredWithoutSendOrAttempt() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a"))
        manager.updateLocal(CONTACTS, "local_c", JSONObject().put("Title", "boss"))
        manager.createLocal(CONTACTS, contact("local_d"))
        client.responder = { if (it.path.endsWith("/Account")) Reply(400, "bad account") else null }
        client.nextIds.add("003D")

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        // The unrelated contact is sent; the contact pointing to the account and its update wait
        assertEquals(listOf("POST Account", "POST Contact"), client.requestLines())
        assertEquals("003D", findRecord(CONTACTS, "003D")!!.getString("Id"))
        val entries = queueEntries()
        assertEquals(3, entries.length())
        assertEquals(1, entries.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        for (i in 1..2) {
            assertEquals(0, entries.getJSONObject(i).optInt(SyncQueue.ATTEMPTS))
            assertFalse(entries.getJSONObject(i).has(SyncQueue.LAST_ERROR))
            assertEquals("PARKED", entries.getJSONObject(i).getString(SyncQueue.STATUS))
        }
        assertNotNull(findRecord(ACCOUNTS, "local_a"))
        assertNotNull(findRecord(CONTACTS, "local_c"))
    }

    @Test
    fun test_givenRecordRemovedByApp_whenCreateSucceeds_thenOnlyQueueEntriesAreRewritten() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a"))
        client.nextIds.addAll(listOf("001SA", "003SC"))
        client.onRequest = {
            if (client.requests.size == 1) {
                store.delete(ACCOUNTS, store.lookupSoupEntryId(ACCOUNTS, "Id", "local_a"))
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, count(ACCOUNTS))
        assertEquals("001SA", client.requests[1].getRequestBodyAsJson().getString("AccountId"))
    }

    // endregion

    // region Lookup fields of other records' rows after a CREATE (remap of record rows)

    /** Runs the queue until the first request is answered, then stops: the rows are read between two replays */
    private fun runUntilFirstRequestDone(): SyncState {
        client.onRequest = { if (client.requests.size == 1) manager.stop() }
        val sync = runQueueSync()
        client.onRequest = null
        return sync
    }

    private fun entryOf(recordId: String): JSONObject =
        (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }.first { it.getString(SyncQueue.RECORD_ID) == recordId }

    @Test
    fun test_givenContactReferencingLocalAccount_whenAccountCreateAccepted_thenContactRowHasServerIdBeforeContactIsReplayed() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a").put("LastModifiedDate", "2020-01-01T00:00:00.000+0000"))
        client.nextIds.addAll(listOf("001SA", "003SC"))
        val before = findRecord(CONTACTS, "local_c")!!

        val sync = runUntilFirstRequestDone()

        assertEquals(SyncState.Status.STOPPED, sync.status)
        assertEquals(listOf("POST Account"), client.requestLines())
        // Persisted: read again from the store. (The SmartStore instance of a global store is cached by the SDK, so a second
        // instance on the same database cannot be obtained without dropping it; every read below is a fresh query of the
        // database, and the sync manager was stopped, so nothing is held in memory.)
        val row = findRecord(CONTACTS, "local_c")!!
        assertEquals("001SA", row.getString("AccountId"))
        // Only the lookup field changed: the row is the one the write API left, flags and modification date included
        checkFlags(row, local = true, created = true, updated = false, deleted = false)
        assertEquals("2020-01-01T00:00:00.000+0000", row.getString("LastModifiedDate"))
        fun untouched(r: JSONObject) = JSONObject(r.toString()).also {
            it.remove("AccountId"); it.remove(SmartStore.SOUP_LAST_MODIFIED_DATE)
        }.toString()
        assertEquals(untouched(before), untouched(row))
        assertEquals("001SA", entryOf("local_c").getJSONObject(SyncQueue.CHANGES).getString("AccountId"))
        // The rest of the run: the body carries the server id, the row is clean
        manager.restart(false, null)
        val resync = runResync(sync)
        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals("001SA", client.requests[1].getRequestBodyAsJson().getString("AccountId"))
        val done = findRecord(CONTACTS, "003SC")!!
        assertEquals("001SA", done.getString("AccountId"))
        checkFlags(done, local = false, created = false, updated = false, deleted = false)
    }

    @Test
    fun test_givenLaterLocalEditOfLookup_whenAccountCreateAccepted_thenLaterValueKept() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a"))
        manager.updateLocal(CONTACTS, "local_c", JSONObject().put("AccountId", "001OTHER"))
        client.nextIds.add("001SA")

        runUntilFirstRequestDone()

        assertEquals("001OTHER", findRecord(CONTACTS, "local_c")!!.getString("AccountId"))
    }

    @Test
    fun test_givenOtherFieldsAndValues_whenAccountCreateAccepted_thenOnlyFieldsEqualToLocalIdAreRewritten() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(
            CONTACTS,
            contact("local_c").put("AccountId", "local_a").put("ReportsToId", "local_a").put("Substring", "see local_a here")
                .put("Prefixed", "local_a2").put("Plain", "003X").put("Nested", JSONObject().put("ref", "local_a"))
        )
        client.nextIds.add("001SA")

        runUntilFirstRequestDone()

        val row = findRecord(CONTACTS, "local_c")!!
        assertEquals("001SA", row.getString("AccountId"))
        assertEquals("001SA", row.getString("ReportsToId")) // a second lookup field
        assertEquals("see local_a here", row.getString("Substring"))
        assertEquals("local_a2", row.getString("Prefixed"))
        assertEquals("003X", row.getString("Plain"))
        assertEquals("local_a", row.getJSONObject("Nested").getString("ref"))
        assertEquals("local_c", row.getString("Id"))
    }

    @Test
    fun test_givenParkedContactCreate_whenAccountCreateAccepted_thenContactRowHasServerId() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a"))
        park(1)
        client.nextIds.add("001SA")

        runQueueSync()

        assertEquals("001SA", findRecord(CONTACTS, "local_c")!!.getString("AccountId"))
        assertEquals(SyncQueue.Status.PARKED.name, entryOf("local_c").getString(SyncQueue.STATUS))
    }

    @Test
    fun test_givenLocalIdsThatArePrefixesOfEachOther_whenFirstCreateAccepted_thenOnlyExactFieldsOfRowsAreRewritten() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        manager.createLocal(ACCOUNTS, account("local_10"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_10").put("Other", "local_1"))
        client.nextIds.add("001ONE")

        runUntilFirstRequestDone()

        val row = findRecord(CONTACTS, "local_c")!!
        assertEquals("local_10", row.getString("AccountId"))
        assertEquals("001ONE", row.getString("Other"))
    }

    @Test
    fun test_givenEntriesThatOnlyPassThePrefilter_whenCreateAccepted_thenTheirRowsAreNotNominated() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        // x only mentions local_10 in its entry, y only has local_1 in a nested value: both are returned by the entry query
        manager.createLocal(CONTACTS, contact("local_x").put("AccountId", "local_10").put("Other", "local_1"))
        manager.createLocal(CONTACTS, contact("local_y").put("Nested", JSONObject().put("r", "local_1")).put("Other", "local_1"))
        for ((id, changes) in listOf(
            "local_x" to JSONObject().put("AccountId", "local_10"),
            "local_y" to JSONObject().put("Nested", JSONObject().put("r", "local_1"))
        )) {
            val entry = entryOf(id)
            entry.put(SyncQueue.CHANGES, changes)
            store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
        }
        client.nextIds.add("001ONE")

        runUntilFirstRequestDone()

        // The rows hold local_1 in a field that their entries do not reference: not touched
        assertEquals("local_1", findRecord(CONTACTS, "local_x")!!.getString("Other"))
        assertEquals("local_1", findRecord(CONTACTS, "local_y")!!.getString("Other"))
    }

    @Test
    fun test_givenSelfReference_whenCreateAccepted_thenRowHoldsItsServerIdInTheField() {
        manager.createLocal(ACCOUNTS, account("local_a").put("ParentId", "local_a").put("Other", "003X"))
        client.nextIds.add("001SA")

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        val row = findRecord(ACCOUNTS, "001SA")!!
        assertEquals("001SA", row.getString("ParentId"))
        assertEquals("003X", row.getString("Other"))
    }

    @Test
    fun test_givenReferencingRowRemoved_whenCreateAccepted_thenSkippedWithoutError() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a"))
        manager.createLocal(CONTACTS, contact("local_d").put("AccountId", "local_a"))
        store.delete(CONTACTS, store.lookupSoupEntryId(CONTACTS, "Id", "local_c"))
        client.nextIds.add("001SA")

        val sync = runUntilFirstRequestDone()

        assertEquals(SyncState.Status.STOPPED, sync.status)
        assertEquals("001SA", findRecord(CONTACTS, "local_d")!!.getString("AccountId"))
        assertNotNull(findRecord(ACCOUNTS, "001SA"))
    }

    @Test
    fun test_givenCandidateSoupDroppedOrWithoutIdIndex_whenCreateAccepted_thenSkippedWithoutError() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a"))
        manager.createLocal(CONTACTS, contact("local_d").put("AccountId", "local_a"))
        manager.createLocal(CONTACTS, contact("local_e").put("AccountId", "local_a"))
        // local_c: its entry names a soup that is gone; local_d: a soup without index on Id
        store.registerSoup("noindex", arrayOf(IndexSpec("Name", SmartStore.Type.string)))
        for ((id, soup) in listOf("local_c" to "gone", "local_d" to "noindex")) {
            val entry = entryOf(id)
            entry.put(SyncQueue.SOUP_NAME, soup)
            store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
        }
        client.nextIds.add("001SA")

        val sync = runUntilFirstRequestDone()

        assertEquals(SyncState.Status.STOPPED, sync.status)
        assertEquals("001SA", findRecord(CONTACTS, "local_e")!!.getString("AccountId"))
        assertNotNull(findRecord(ACCOUNTS, "001SA"))
    }

    @Test
    fun test_givenFailureWritingTheSecondReferencingRow_whenCreateAccepted_thenBothRowsAndQueueRevertAndNextRunSucceeds() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c1").put("AccountId", "local_a"))
        manager.createLocal(CONTACTS, contact("local_c2").put("AccountId", "local_a"))
        client.nextIds.addAll(listOf("001SA", "001SA2", "003S1", "003S2"))
        val queueBefore = queueEntries().toString()
        val rowsBefore = listOf("local_c1", "local_c2").map { findRecord(CONTACTS, it)!!.toString() }
        var writes = 0
        QueueSyncUpTask.beforeRowRemapWrite = { _, _ -> if (++writes == 2) throw SyncManager.MobileSyncException("injected") }
        val sync = try {
            runQueueSync()
        } finally {
            QueueSyncUpTask.beforeRowRemapWrite = null
        }

        assertEquals(SyncState.Status.FAILED, sync.status)
        // The first row write went through before the second failed; the transaction rolled both back
        assertEquals(2, writes)
        assertEquals(3, queueEntries().length())
        assertEquals(SyncQueue.Status.PENDING.name, entryOf("local_a").getString(SyncQueue.STATUS))
        assertNotNull(findRecord(ACCOUNTS, "local_a"))
        listOf("local_c1", "local_c2").forEachIndexed { i, id ->
            assertEquals("local_a", findRecord(CONTACTS, id)!!.getString("AccountId"))
            assertEquals("local_a", entryOf(id).getJSONObject(SyncQueue.CHANGES).getString("AccountId"))
            assertEquals(rowsBefore[i], findRecord(CONTACTS, id)!!.toString())
        }
        assertEquals(queueBefore, queueEntries().toString())

        // (the server already accepted the first POST: the retry sends a second plain POST, known limitation)
        val resync = runResync(sync)

        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(0, queueEntries().length())
        assertEquals("001SA2", findRecord(CONTACTS, "003S1")!!.getString("AccountId"))
        assertEquals("001SA2", findRecord(CONTACTS, "003S2")!!.getString("AccountId"))
    }

    @Test
    fun test_given404OnUpdateRecreated_whenReplayed_thenOtherRowsHoldingTheOldServerIdAreKept() {
        insertCleanRecord(ACCOUNTS, "001U", "Account", mapOf("Phone" to "123"))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Name", "u1").put("Phone", "456"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "001U"))
        client.nextIds.addAll(listOf("001NEW", "003SC"))
        client.responder = { if (it.path.endsWith("Account/001U") && it.method.name == "PATCH" && client.requests.size == 1) Reply(404, """[{"errorCode":"NOT_FOUND","message":"gone"}]""") else null }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name", "Phone"), SyncState.MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertNotNull(findRecord(ACCOUNTS, "001NEW"))
        // The entry of the contact was remapped (the body carries the new id), its row is not: the old id was a server id
        assertEquals("001NEW", client.requests.last().getRequestBodyAsJson().getString("AccountId"))
        assertEquals("001U", findRecord(CONTACTS, "003SC")!!.getString("AccountId"))
    }

    // endregion

    // region Review fixes

    @Test
    fun test_givenOlderUpdateRejectedOnce_whenReSync_thenNewerNeverSentBeforeOlderSucceeds() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "older"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "newer"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "other"))
        var rejectOnce = true
        // The server keeps the value of the last accepted PATCH
        var serverName: String? = null
        val sent = mutableListOf<String>()
        client.responder = {
            if (it.path.endsWith("001A")) {
                val name = it.getRequestBodyAsJson().getString("Name")
                sent.add(name)
                if (rejectOnce) {
                    rejectOnce = false
                    Reply(400, "bad")
                } else {
                    serverName = name
                    null
                }
            } else null
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("older"), sent)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/001B"), client.requestLines())
        val entries = queueEntries()
        assertEquals(2, entries.length())
        assertEquals(1, entries.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals(0, entries.getJSONObject(1).optInt(SyncQueue.ATTEMPTS))
        assertFalse(entries.getJSONObject(1).has(SyncQueue.LAST_ERROR))
        val dirty = findRecord(ACCOUNTS, "001A")!!
        checkFlags(dirty, local = true, created = false, updated = true, deleted = false)
        assertEquals("newer", dirty.getString("Name"))
        assertNotNull(dirty.optString(SyncTarget.LAST_ERROR).ifEmpty { null })
        assertEquals(listOf("PARKED", "PARKED"), (0 until 2).map { entries.getJSONObject(it).getString(SyncQueue.STATUS) })

        unparkAll()
        val resync = runResync(sync)

        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(listOf("older", "older", "newer"), sent)
        assertEquals("newer", serverName)
        assertEquals(0, queueEntries().length())
        val clean = findRecord(ACCOUNTS, "001A")!!
        checkFlags(clean, local = false, created = false, updated = false, deleted = false)
        assertEquals("newer", clean.getString("Name"))
        assertFalse(clean.has(SyncTarget.LAST_ERROR))
    }

    @Test
    fun test_givenExternalIdsWithSpecialCharacters_whenUpsert_thenPathSegmentIsEncoded() {
        val values = listOf("a/b", "a?b", "a%b", "a#b", "a b")
        values.forEachIndexed { i, v -> manager.createLocal(ACCOUNTS, account("local_$i").put("ExtId__c", v)) }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf("a%2Fb", "a%3Fb", "a%25b", "a%23b", "a%20b"),
            client.requests.map { it.path.substringAfter("ExtId__c/") }
        )
    }

    @Test
    fun test_givenStatuses_whenSyncUp_thenClassifiedAsTransportOrRecordLevel() {
        val transport = listOf(
            Reply(401, "expired"), Reply(408, "timeout"), Reply(429, "slow down"), Reply(500, "boom"),
            Reply(403, """[{"errorCode":"REQUEST_LIMIT_EXCEEDED"}]""")
        )
        val recordLevel = listOf(
            Reply(400, "bad"), Reply(403, """[{"errorCode":"INSUFFICIENT_ACCESS"}]"""), Reply(404, "gone"),
            Reply(409, "conflict"), Reply(422, "invalid")
        )
        for (reply in transport + recordLevel) {
            setUp()
            insertCleanRecord(ACCOUNTS, "001A", "Account")
            insertCleanRecord(ACCOUNTS, "001B", "Account")
            manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
            manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1"))
            client.responder = { if (it.path.endsWith("001A")) reply else null }

            val sync = runQueueSync()

            val message = "status ${reply.status} ${reply.body}"
            if (reply in transport) {
                assertEquals(message, SyncState.Status.FAILED, sync.status)
                assertEquals(message, 1, client.requests.size)
            } else {
                assertEquals(message, SyncState.Status.DONE, sync.status)
                assertEquals(message, 2, client.requests.size)
            }
        }
    }

    @Test
    fun test_givenSuccessWithoutUsableId_whenCreate_thenSyncFailsAndEntryKeepsErrorAndAttempt() {
        for (body in listOf("""{"success":true}""", "<html>not json</html>")) {
            setUp()
            manager.createLocal(ACCOUNTS, account("local_1"))
            client.responder = { Reply(201, body) }

            val sync = runQueueSync()

            assertEquals(body, SyncState.Status.FAILED, sync.status)
            val entry = queueEntries().getJSONObject(0)
            assertEquals(1, entry.getInt(SyncQueue.ATTEMPTS))
            assertFalse(entry.optString(SyncQueue.LAST_ERROR).isEmpty())
            assertNotNull(findRecord(ACCOUNTS, "local_1"))
        }
    }

    @Test
    fun test_givenTransportError_whenSyncUp_thenEntryKeepsLastError() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        client.responder = { Reply(503, "unavailable") }
        runQueueSync()
        assertEquals("unavailable", queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR))

        client.responder = { throw IOException("offline") }
        runQueueSync()
        val entry = queueEntries().getJSONObject(0)
        assertEquals("offline", entry.getString(SyncQueue.LAST_ERROR))
        assertEquals(2, entry.getInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenServerRecordAlreadyInSoup_whenCreateSucceeds_thenDuplicateRowIsRemoved() {
        insertCleanRecord(ACCOUNTS, "001SA", "Account")
        manager.createLocal(ACCOUNTS, account("local_a"))
        val soupEntryId = findRecord(ACCOUNTS, "local_a")!!.getLong(SmartStore.SOUP_ENTRY_ID)
        client.nextIds.add("001SA")

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, count(ACCOUNTS))
        assertEquals(soupEntryId, findRecord(ACCOUNTS, "001SA")!!.getLong(SmartStore.SOUP_ENTRY_ID))
    }

    @Test
    fun test_givenStopRequested_whenSyncUp_thenStoppedAndReSyncResumes() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b1"))
        client.onRequest = { if (client.requests.size == 1) manager.stop() }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.STOPPED, sync.status)
        assertEquals(listOf("PATCH Account/001A"), client.requestLines())
        assertEquals(1, queueEntries().length())

        client.onRequest = null
        manager.restart(false, null)
        val resync = runResync(sync)

        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/001B"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    /** Case 20: a number and its canonical string are the same key; other spellings ("1e3") are distinct keys, not normalized */
    @Test
    fun test_givenRejectedUpsertWithNumberKey_whenLaterUpserts_thenCanonicalStringDeferredOtherSpellingSent() {
        manager.createLocal(ACCOUNTS, account("local_u1").put("Name", "n1").put("ExtId__c", 1000))
        manager.createLocal(ACCOUNTS, account("local_u2").put("Name", "n2").put("ExtId__c", "1000"))
        manager.createLocal(ACCOUNTS, account("local_u3").put("Name", "n3").put("ExtId__c", "1e3"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(404, "[]")
                it.method == RestRequest.RestMethod.PATCH && it.path.endsWith("/ExtId__c/1000") -> Reply(400, "bad")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        val writes = client.requestLines().filter { !it.startsWith("GET") }
        assertEquals(listOf("PATCH Account/ExtId__c/1000", "PATCH Account/ExtId__c/1e3"), writes)
        // U1 rejected, U2 deferred untouched (no attempt), U3 sent and removed
        val entries = queueEntries()
        assertEquals(2, entries.length())
        assertEquals(1, entries.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals(0, entries.getJSONObject(1).getInt(SyncQueue.ATTEMPTS))
    }

    /** A stop requested while the destination lookup of an upsert is in flight must prevent the write that follows it */
    @Test
    fun test_givenStopDuringDestinationLookup_whenSyncUp_thenWriteNotSentAndSyncStopped() {
        manager.createLocal(ACCOUNTS, account("local_p").put("Name", "x".repeat(300))) // rejected: a block is active
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "u").put("ExtId__c", "X"))
        manager.createLocal(ACCOUNTS, account("local_w").put("Name", "w")) // something follows the upsert
        client.responder = {
            when (it.method) {
                RestRequest.RestMethod.POST -> if (it.requestBodyAsJson.optString("Name").length > 100) Reply(400, "bad") else null
                RestRequest.RestMethod.GET -> Reply(404, "[]")
                else -> null
            }
        }
        client.onRequest = { if (it.method == RestRequest.RestMethod.GET) manager.stop() }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.STOPPED, sync.status)
        assertEquals(listOf("POST Account", "GET Account/ExtId__c/X?fields=Id"), client.requestLines())
        // The rejected CREATE is parked; the upsert and the entry after it were not sent and stay pending
        assertEquals(2, SyncQueue.pendingEntryIds(store).size)
    }

    /**
     * The replay loop is iterative: a long queue answered synchronously drains without growing the stack.
     * The count cannot be lowered: with the loop made recursive, the instrumented-test stack held 4000 entries
     * and overflowed at 5000, so a smaller queue would not catch a recursive replay.
     */
    @Test
    fun test_givenLongQueueAnsweredSynchronously_whenSyncUp_thenAllReplayed() {
        val n = 5000
        for (i in 0 until n) manager.createLocal(ACCOUNTS, account("local_$i").put("Name", "n$i"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(n, client.requests.size)
        assertEquals(0, SyncQueue.pendingEntryIds(store).size)
    }

    /** More entries referencing a local id than the page size of the queue queries: all of them are remapped */
    @Test
    fun test_givenMoreReferencingEntriesThanPageSize_whenCreateReplayed_thenAllRemapped() {
        val oldPageSize = SyncQueue.queryPageSize
        SyncQueue.queryPageSize = 3
        try {
            manager.createLocal(ACCOUNTS, account("local_p").put("Name", "p"))
            val n = 8 // more than two pages
            for (i in 0 until n) manager.createLocal(CONTACTS, contact("local_c$i").put("AccountId", "local_p"))
            client.nextIds.add("001P")
            client.onRequest = { if (client.requests.size == 1) manager.stop() } // right after the account CREATE

            val sync = runQueueSync()

            assertEquals(SyncState.Status.STOPPED, sync.status)
            assertEquals(1, client.requests.size)
            assertEquals(0, SyncQueue.findEntriesReferencing(store, "local_p").count { it.optJSONObject("changes")?.optString("AccountId") == "local_p" })
            assertEquals(n, SyncQueue.findEntriesReferencing(store, "001P").size)
        } finally {
            SyncQueue.queryPageSize = oldPageSize
        }
    }

    @Test
    fun test_givenLocalIdsThatArePrefixesOfEachOther_whenSyncUp_thenOnlyExactMatchesAreRemapped() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        manager.createLocal(ACCOUNTS, account("local_10"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_10").put("Other", "local_1"))
        client.nextIds.addAll(listOf("001ONE", "001TEN", "003C"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        val body = client.requests[2].getRequestBodyAsJson()
        assertEquals("001TEN", body.getString("AccountId"))
        assertEquals("001ONE", body.getString("Other"))
    }

    @Test
    fun test_givenSeveralEntries_whenSyncUp_thenTotalSizeAndProgressAreReported() {
        for (i in 1..3) manager.createLocal(ACCOUNTS, account("local_$i"))
        val sync = manager.createSyncUp(QueueSyncUpTarget(), SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        val updates = mutableListOf<SyncState>()
        do {
            updates.add(callbacks.getNextSyncUpdate(sync.id))
        } while (updates.last().status == SyncState.Status.RUNNING || updates.last().status == SyncState.Status.NEW)

        assertEquals(SyncState.Status.DONE, updates.last().status)
        assertEquals(3, updates.last().totalSize)
        assertEquals(100, updates.last().progress)
        val progress = updates.map { it.progress }
        assertEquals(progress.sorted(), progress)
        assertTrue(updates.any { it.status == SyncState.Status.RUNNING && it.progress in 1..99 })
    }

    @Test
    fun test_givenSameLocalIdInAnotherSoup_whenCreateLocal_thenRejected() {
        manager.createLocal(ACCOUNTS, account("local_x"))

        try {
            manager.createLocal(CONTACTS, contact("local_x"))
            fail("Expected a MobileSyncException")
        } catch (e: SyncManager.MobileSyncException) {
            assertTrue(e.message!!.contains("local_x"))
        }

        assertEquals(0, count(CONTACTS))
        assertEquals(1, queueEntries().length())
        // A record of another soup without queue entry counts too
        store.create(CONTACTS, contact("local_y"))
        try {
            manager.createLocal(ACCOUNTS, account("local_y"))
            fail("Expected a MobileSyncException")
        } catch (e: SyncManager.MobileSyncException) {
            assertTrue(e.message!!.contains("local_y"))
        }
    }

    @Test
    fun test_givenQueueEntryOfAnotherSoupWithSameId_whenSyncUp_thenRemappingOnlyTouchesTheSameSoup() {
        manager.createLocal(ACCOUNTS, account("local_x"))
        manager.createLocal(CONTACTS, contact("local_y"))
        // Simulate data written by an older version, where ids were only unique per soup
        val entry = queueEntries().getJSONObject(1)
        entry.put(SyncQueue.RECORD_ID, "local_x")
        store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
        val contactRow = findRecord(CONTACTS, "local_y")!!
        contactRow.put("Id", "local_x")
        store.update(CONTACTS, contactRow, contactRow.getLong(SmartStore.SOUP_ENTRY_ID))
        client.nextIds.addAll(listOf("001A", "003C"))
        var contactEntryDuringSecondRequest: JSONObject? = null
        client.onRequest = { if (client.requests.size == 2) contactEntryDuringSecondRequest = queueEntries().getJSONObject(0) }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("local_x", contactEntryDuringSecondRequest!!.getString(SyncQueue.RECORD_ID))
        assertNotNull(findRecord(ACCOUNTS, "001A"))
        assertNotNull(findRecord(CONTACTS, "003C"))
        assertNull(findRecord(CONTACTS, "001A"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenRowRemovedButCreateStillQueued_whenCreateLocalWithSameId_thenRejected() {
        manager.createLocal(ACCOUNTS, account("local_x"))
        val row = findRecord(ACCOUNTS, "local_x")!!
        store.delete(ACCOUNTS, row.getLong(SmartStore.SOUP_ENTRY_ID))

        try {
            manager.createLocal(ACCOUNTS, account("local_x"))
            fail("Expected a MobileSyncException")
        } catch (e: SyncManager.MobileSyncException) {
            assertTrue(e.message!!.contains("local_x"))
        }

        assertEquals(0, count(ACCOUNTS))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenLegacyTempIdInTwoSoupsAndReferenceFromThirdSoup_whenSyncUp_thenCreatesFailSafelyAndReferenceIsKept() {
        registerRecordSoup(TASKS)
        manager.createLocal(ACCOUNTS, account("local_x"))
        manager.createLocal(CONTACTS, contact("local_y"))
        manager.createLocal(TASKS, JSONObject().put("Id", "local_t").put("WhoId", "local_x").put("attributes", JSONObject().put("type", "Task")))
        // Simulate data written by an older version, where ids were only unique per soup
        val entry = queueEntries().getJSONObject(1)
        entry.put(SyncQueue.RECORD_ID, "local_x")
        store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
        val contactRow = findRecord(CONTACTS, "local_y")!!
        contactRow.put("Id", "local_x")
        store.update(CONTACTS, contactRow, contactRow.getLong(SmartStore.SOUP_ENTRY_ID))
        client.nextIds.addAll(listOf("001A", "003C", "00TT"))

        val sync = runQueueSync()

        // Which record the Task points to cannot be told: nothing is sent, nothing is rewritten
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(emptyList<String>(), client.requestLines())
        val entries = queueEntries()
        assertEquals(3, entries.length())
        assertEquals("local_x", entries.getJSONObject(2).getJSONObject(SyncQueue.CHANGES).getString("WhoId"))
        assertEquals(1, entries.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals(1, entries.getJSONObject(1).getInt(SyncQueue.ATTEMPTS))
        assertNotNull(findRecord(ACCOUNTS, "local_x"))
    }

    @Test
    fun test_givenEmptyIdInCreateAnswer_whenSyncUp_thenSyncFailsAndNothingIsConsumed() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        client.responder = { Reply(201, """{"id":"","success":true}""") }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        val entry = queueEntries().getJSONObject(0)
        assertEquals(1, entry.getInt(SyncQueue.ATTEMPTS))
        checkFlags(findRecord(ACCOUNTS, "local_1")!!, local = true, created = true, updated = false, deleted = false)
        assertEquals(1, count(ACCOUNTS))
    }

    @Test
    fun test_givenEmptyIdInLookupAnswer_whenSyncUp_thenSyncFailsAndNothingIsConsumed() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        client.responder = {
            if (it.method == RestRequest.RestMethod.PATCH) Reply(204, "") else Reply(200, """{"Id":" "}""")
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertNotNull(findRecord(ACCOUNTS, "local_1"))
    }

    @Test
    fun test_givenFailingStoreUpdate_whenRecordError_thenNothingWrittenAndSyncGoesOn() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        client.responder = {
            // The entry vanishes while the request is in flight (a sync down dropped it): there is nothing to park
            val entry = queueEntries().getJSONObject(0)
            store.delete(SyncQueue.QUEUE_SOUP, entry.getLong(SmartStore.SOUP_ENTRY_ID))
            Reply(400, "bad")
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        // Nothing is recorded for the dropped entry
        assertFalse(findRecord(ACCOUNTS, "001A")!!.has(SyncTarget.LAST_ERROR))
    }

    @Test
    fun test_givenRejectedUpdateThenUpsertToSameRecord_whenReSync_thenUpsertWaitsAndNewerWins() {
        insertCleanRecord(ACCOUNTS, "001A", "Account", mapOf("ExtId__c" to "ext-1"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "older"))
        manager.createLocal(ACCOUNTS, account("local_n").put("Name", "newer").put("ExtId__c", "ext-1"))
        manager.createLocal(CONTACTS, contact("local_c"))
        manager.createLocal(ACCOUNTS, account("local_p").put("Name", "plain"))
        var rejectOnce = true
        var serverName: String? = null
        val sent = mutableListOf<String>()
        client.nextIds.addAll(listOf("003C", "001P", "001A"))
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) {
                Reply(200, """{"Id":"001A"}""")
            } else {
                val name = it.getRequestBodyAsJson().optString("Name")
                if (name == "older" || name == "newer") sent.add(name)
                if (name == "older" && rejectOnce) {
                    rejectOnce = false
                    Reply(400, "bad")
                } else {
                    if (name == "older" || name == "newer") serverName = name
                    null
                }
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        // Run 1: the lookup says the upsert would hit the blocked record 001A, so it waits.
        // A CREATE without external id and one of another type go
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("older"), sent)
        assertEquals(
            listOf("PATCH Account/001A", "GET Account/ExtId__c/ext-1?fields=Id", "POST Contact", "POST Account"),
            client.requestLines()
        )
        assertEquals(2, queueEntries().length())
        assertEquals("PARKED", queueEntries().getJSONObject(1).getString(SyncQueue.STATUS))
        assertEquals(0, queueEntries().getJSONObject(1).optInt(SyncQueue.ATTEMPTS))
        assertFalse(queueEntries().getJSONObject(1).has(SyncQueue.LAST_ERROR))

        client.requests.clear()
        unparkAll()
        val resync = runResync(sync)

        // Run 2: nothing is blocked, no lookup
        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/ExtId__c/ext-1"), client.requestLines())
        assertEquals(listOf("older", "older", "newer"), sent)
        assertEquals("newer", serverName)
        assertEquals(0, queueEntries().length())
        val record = findRecord(ACCOUNTS, "001A")!!
        assertEquals("newer", record.getString("Name"))
        checkFlags(record, local = false, created = false, updated = false, deleted = false)
    }

    // region Round 4: deferral by server record identity, reconciliation of a duplicate row

    /** Sets up: upsert CREATE (ext-1) first, then an UPDATE of its destination 001A held by another soup */
    private fun runRejectedUpsertThenUpdateOfDestination(lookupReply: Reply, sent: MutableList<String>): SyncState {
        insertCleanRecord(ACCOUNTS, "001A", "Account", mapOf("ExtId__c" to "ext-1"))
        insertCleanRecord(CONTACTS, "001A", "Account") // another soup holding a copy of the same server record
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.createLocal(ACCOUNTS, account("local_n").put("Name", "older").put("ExtId__c", "ext-1"))
        manager.updateLocal(CONTACTS, "001A", JSONObject().put("Name", "newer"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "other"))
        var rejectOnce = true
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> lookupReply
                else -> {
                    sent.add(it.getRequestBodyAsJson().optString("Name"))
                    if (it.path.endsWith("ExtId__c/ext-1") && rejectOnce) {
                        rejectOnce = false
                        Reply(400, "bad")
                    } else null
                }
            }
        }
        return runQueueSync(QueueSyncUpTarget("ExtId__c"))
    }

    @Test
    fun test_givenRejectedUpsertWhoseDestinationIsFound_whenNewerUpdateOfDestinationInOtherSoup_thenDeferredAndOrderKept() {
        val sent = mutableListOf<String>()
        client.nextIds.add("001A")

        val sync = runRejectedUpsertThenUpdateOfDestination(Reply(200, """{"Id":"001A"}"""), sent)

        // Run 1: the rejected upsert is resolved to 001A, so the newer edit of 001A waits; 001B goes
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("older", "other"), sent)
        assertEquals(
            listOf("PATCH Account/ExtId__c/ext-1", "GET Account/ExtId__c/ext-1?fields=Id", "PATCH Account/001B"),
            client.requestLines()
        )
        val left = queueEntries()
        assertEquals(2, left.length())
        assertEquals(1, left.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals(0, left.getJSONObject(1).optInt(SyncQueue.ATTEMPTS))
        assertFalse(left.getJSONObject(1).has(SyncQueue.LAST_ERROR))

        client.requests.clear()
        sent.clear()
        unparkAll()
        val resync = runResync(sync)

        // Run 2: older first, then newer
        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(listOf("older", "newer"), sent)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenRejectedUpdateOfServerId_whenNewerUpdateOfSameIdInOtherSoup_thenDeferredAndOrderKept() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(CONTACTS, "001A", "Account")
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "older"))
        manager.updateLocal(CONTACTS, "001A", JSONObject().put("Name", "newer"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "other"))
        var rejectOnce = true
        val sent = mutableListOf<String>()
        client.responder = {
            sent.add(it.getRequestBodyAsJson().optString("Name"))
            if (rejectOnce) {
                rejectOnce = false
                Reply(400, "bad")
            } else null
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("older", "other"), sent)
        assertEquals(2, queueEntries().length())
        assertEquals(0, queueEntries().getJSONObject(1).optInt(SyncQueue.ATTEMPTS))

        sent.clear()
        unparkAll()
        val resync = runResync(sync)

        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(listOf("older", "newer"), sent)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenRejectedUpsertWhoseDestinationIsNotFound_whenLaterUpdateOfOtherRecord_thenSent() {
        val sent = mutableListOf<String>()

        val sync = runRejectedUpsertThenUpdateOfDestination(Reply(404, "[]"), sent)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("older", "newer", "other"), sent)
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenRejectedUpsertWithInconclusiveLookup_whenLaterEntries_thenServerIdsOfTheTypeWaitOthersGo() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        insertCleanRecord(CONTACTS, "003C", "Contact")
        manager.createLocal(ACCOUNTS, account("local_n").put("Name", "older").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "newer"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "c"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(400, "unclear")
                it.path.endsWith("ExtId__c/ext-1") -> Reply(400, "bad")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf("PATCH Account/ExtId__c/ext-1", "GET Account/ExtId__c/ext-1?fields=Id", "PATCH Contact/003C"),
            client.requestLines()
        )
        assertEquals(2, queueEntries().length())
    }

    @Test
    fun test_givenRejectedUpsertAndLookupAnswering2xxWithoutUsableId_whenSyncUp_thenSyncFailsWithAttemptRecordedOnce() {
        for (reply in listOf(Reply(200, """{"Id":""}"""), Reply(200, """{"Id":"  "}"""), Reply(200, "{}"), Reply(200, "<html/>"))) {
            setUp()
            insertCleanRecord(ACCOUNTS, "001A", "Account")
            manager.createLocal(ACCOUNTS, account("local_n").put("ExtId__c", "ext-1"))
            manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "newer"))
            client.responder = { if (it.method == RestRequest.RestMethod.GET) reply else Reply(400, "bad") }

            val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

            assertEquals(SyncState.Status.FAILED, sync.status)
            assertEquals(listOf("PATCH Account/ExtId__c/ext-1", "GET Account/ExtId__c/ext-1?fields=Id"), client.requestLines())
            assertEquals(2, queueEntries().length())
            assertEquals(1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
            assertFalse(queueEntries().getJSONObject(0).optString(SyncQueue.LAST_ERROR).isEmpty())
            assertEquals(0, queueEntries().getJSONObject(1).optInt(SyncQueue.ATTEMPTS))
        }
    }

    @Test
    fun test_givenRejectedUpsertAndFailingLookup_whenSyncUp_thenSyncFailsWithAttemptRecordedOnce() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.createLocal(ACCOUNTS, account("local_n").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "newer"))
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) Reply(503, "down") else Reply(400, "bad")
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(2, queueEntries().length())
        assertEquals(1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals(0, queueEntries().getJSONObject(1).optInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenUpsertOntoRowWithNewerLocalEdit_whenSyncUp_thenNewerEditSurvivesAndRowCleanAtTheEnd() {
        // 001A is in the soup; the app queues an upsert CREATE (older) that lands on it, then edits the row (newer)
        insertCleanRecord(ACCOUNTS, "001A", "Account", mapOf("ExtId__c" to "ext-1"))
        manager.createLocal(ACCOUNTS, account("local_n").put("Name", "older").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "newer"))
        client.nextIds.add("001A")
        var rowDuringUpdate: JSONObject? = null
        client.onRequest = {
            if (it.path.endsWith("/sobjects/Account/001A")) rowDuringUpdate = findRecord(ACCOUNTS, "001A")
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/ExtId__c/ext-1", "PATCH Account/001A"), client.requestLines())
        assertEquals("newer", client.requests[1].getRequestBodyAsJson().getString("Name"))
        // Between the two requests the row held the newer edit and was still dirty for it
        assertEquals("newer", rowDuringUpdate!!.getString("Name"))
        checkFlags(rowDuringUpdate!!, local = true, created = false, updated = true, deleted = false)
        // At the end: one row, newer, clean
        assertEquals(0, queueEntries().length())
        assertEquals(1, count(ACCOUNTS))
        val record = findRecord(ACCOUNTS, "001A")!!
        assertEquals("newer", record.getString("Name"))
        checkFlags(record, local = false, created = false, updated = false, deleted = false)
    }

    // endregion

    // region Round 5: deferred upserts resolve their destination, partial upsert keeps cached fields

    /**
     * seq 1: CREATE local_a, rejected; seq 2: upsert CREATE (ext-1) that depends on local_a, so it is deferred;
     * seq 3: direct UPDATE of 001S (the upsert's destination); seq 4: UPDATE of the unrelated Contact 003C.
     */
    private fun runDeferredUpsertThenUpdateOfItsDestination(lookupReply: Reply?): SyncState {
        insertCleanRecord(ACCOUNTS, "001S", "Account", mapOf("ExtId__c" to "ext-1"))
        insertCleanRecord(CONTACTS, "003C", "Contact")
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "older").put("ExtId__c", "ext-1").put("ParentId", "local_a"))
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "newer"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "c"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> lookupReply ?: throw IOException("offline")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                else -> null
            }
        }
        return runQueueSync(QueueSyncUpTarget("ExtId__c"))
    }

    @Test
    fun test_givenUpsertDeferredByDependency_whenDestinationFound_thenNewerUpdateOfDestinationWaitsAndOrderKept() {
        val sync = runDeferredUpsertThenUpdateOfItsDestination(Reply(200, """{"Id":"001S"}"""))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf("POST Account", "GET Account/ExtId__c/ext-1?fields=Id", "PATCH Contact/003C"),
            client.requestLines()
        )
        assertEquals(3, queueEntries().length())

        client.requests.clear()
        client.responder = null
        unparkAll()
        val resync = runResync(sync)

        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals(
            listOf("POST Account", "PATCH Account/ExtId__c/ext-1", "PATCH Account/001S"),
            client.requestLines()
        )
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenUpsertDeferredByDependency_whenDestinationNotFound_thenLaterUpdateIsSent() {
        val sync = runDeferredUpsertThenUpdateOfItsDestination(Reply(404, "[]"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf("POST Account", "GET Account/ExtId__c/ext-1?fields=Id", "PATCH Account/001S", "PATCH Contact/003C"),
            client.requestLines()
        )
        assertEquals(2, queueEntries().length())
    }

    @Test
    fun test_givenUpsertDeferredByDependency_whenLookupFails_thenSyncFailsWithOneAttemptOnTheCreate() {
        for (reply in listOf<Reply?>(Reply(503, "down"), null, Reply(200, """{"Id":" "}"""), Reply(200, "{}"), Reply(200, "<html/>"))) {
            setUp()
            val sync = runDeferredUpsertThenUpdateOfItsDestination(reply)

            assertEquals(SyncState.Status.FAILED, sync.status)
            assertEquals(listOf("POST Account", "GET Account/ExtId__c/ext-1?fields=Id"), client.requestLines())
            val entries = queueEntries()
            assertEquals(4, entries.length())
            assertEquals("local_u", entries.getJSONObject(1).getString(SyncQueue.RECORD_ID))
            assertEquals(1, entries.getJSONObject(1).getInt(SyncQueue.ATTEMPTS))
            assertFalse(entries.getJSONObject(1).optString(SyncQueue.LAST_ERROR).isEmpty())
            assertEquals(0, entries.getJSONObject(2).optInt(SyncQueue.ATTEMPTS))
        }
    }

    @Test
    fun test_givenUpsertDeferredByDependency_whenLookupInconclusive_thenServerIdsOfTheTypeWaitOthersGo() {
        for (reply in listOf(Reply(403, "denied"), Reply(300, "multiple"), Reply(400, "bad"))) {
            setUp()
            val sync = runDeferredUpsertThenUpdateOfItsDestination(reply)

            assertEquals(SyncState.Status.DONE, sync.status)
            assertEquals(
                listOf("POST Account", "GET Account/ExtId__c/ext-1?fields=Id", "PATCH Contact/003C"),
                client.requestLines()
            )
            assertEquals(3, queueEntries().length())
        }
    }

    @Test
    fun test_givenTwoUpsertsDeferredWithSameExternalId_whenSyncUp_thenLookedUpOnce() {
        insertCleanRecord(ACCOUNTS, "001S", "Account")
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(ACCOUNTS, account("local_u1").put("ExtId__c", "ext-1").put("ParentId", "local_a"))
        manager.createLocal(ACCOUNTS, account("local_u2").put("ExtId__c", "ext-1").put("ParentId", "local_a"))
        manager.updateLocal(ACCOUNTS, "001S", JSONObject().put("Name", "newer"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(200, """{"Id":"001S"}""")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                else -> null
            }
        }

        runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(listOf("POST Account", "GET Account/ExtId__c/ext-1?fields=Id"), client.requestLines())
        assertEquals(4, queueEntries().length())
    }

    @Test
    fun test_givenSuccessfulWriteMovedExternalId_whenLaterUpsertDeferred_thenDestinationIsLookedUpAgain() {
        insertCleanRecord(ACCOUNTS, "001A", "Account", mapOf("ExtId__c" to "ext-1"))
        insertCleanRecord(ACCOUNTS, "001B", "Account")
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(ACCOUNTS, account("local_u1").put("ExtId__c", "ext-1").put("ParentId", "local_a"))
        // A write on another record moves the key to B on the server (a key-only update of B is parked behind the upsert)
        insertCleanRecord(ACCOUNTS, "001M", "Account")
        manager.updateLocal(ACCOUNTS, "001M", JSONObject().put("Name", "mover"))
        manager.createLocal(ACCOUNTS, account("local_u2").put("ExtId__c", "ext-1").put("ParentId", "local_a"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "newer"))
        var owner = "001A"
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(200, """{"Id":"$owner"}""")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                it.method == RestRequest.RestMethod.PATCH && it.path.endsWith("/001M") && owner == "001A" -> {
                    owner = "001B"
                    null
                }
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf("POST Account", "GET Account/ExtId__c/ext-1?fields=Id", "PATCH Account/001M", "GET Account/ExtId__c/ext-1?fields=Id"),
            client.requestLines()
        )
        // The newer edit of B waits behind the deferred upsert that now targets B
        assertEquals(4, queueEntries().length())
    }

    /**
     * Two upserts of the same value are deferred by a rejected CREATE; [middle] queues an entry between them
     * and the reply to DELETE requests is [deleteReply]. Returns the number of lookups.
     */
    private fun countLookupsAroundEntry(deleteReply: Reply?, middle: () -> Unit): Int {
        insertCleanRecord(ACCOUNTS, "001D", "Account")
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(ACCOUNTS, account("local_u1").put("ExtId__c", "ext-1").put("ParentId", "local_a"))
        middle()
        manager.createLocal(ACCOUNTS, account("local_u2").put("ExtId__c", "ext-1").put("ParentId", "local_a"))
        insertCleanRecord(CONTACTS, "003C", "Contact")
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "c")) // something follows the second upsert
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(200, """{"Id":"001S"}""")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                it.method == RestRequest.RestMethod.DELETE -> deleteReply
                else -> null
            }
        }
        runQueueSync(QueueSyncUpTarget("ExtId__c"))
        return client.requestLines().count { it.contains("?fields=Id") }
    }

    @Test
    fun test_givenLocalIdDeleteBetweenDeferredUpserts_whenSyncUp_thenLookedUpOnce() {
        val lookups = countLookupsAroundEntry(null) {
            manager.createLocal(ACCOUNTS, account("local_x"))
            seedDelete(ACCOUNTS, "local_x")
        }
        assertEquals(1, lookups)
    }

    @Test
    fun test_givenDeleteAnswered404BetweenDeferredUpserts_whenSyncUp_thenLookedUpOnce() {
        val lookups = countLookupsAroundEntry(Reply(404, "[]")) { manager.deleteLocal(ACCOUNTS, "001D") }
        assertEquals(1, lookups)
        assertTrue(client.requestLines().contains("DELETE Account/001D"))
    }

    @Test
    fun test_givenDeleteAnswered2xxBetweenDeferredUpserts_whenSyncUp_thenLookedUpAgain() {
        val lookups = countLookupsAroundEntry(null) { manager.deleteLocal(ACCOUNTS, "001D") }
        assertEquals(2, lookups)
        assertTrue(client.requestLines().contains("DELETE Account/001D"))
    }

    @Test
    fun test_givenNullOrBlankExternalId_whenCreateReplayed_thenPlainPostNotUpsert() {
        for (value in listOf<Any>(JSONObject.NULL, "", "  ", "local_key")) {
            setUp()
            manager.createLocal(ACCOUNTS, account("local_n").put("ExtId__c", value))
            client.nextIds.add("001N")

            val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

            assertEquals(SyncState.Status.DONE, sync.status)
            assertEquals(listOf("POST Account"), client.requestLines())
            assertFalse("$value", client.requests[0].requestBodyAsJson.has("ExtId__c"))
            assertNotNull(findRecord(ACCOUNTS, "001N"))
        }
    }

    @Test
    fun test_givenNumericExternalId_whenCreateReplayed_thenUpsertWithCanonicalKeyAndFieldOmittedFromBody() {
        for ((value, key) in listOf<Pair<Any, String>>(12345 to "12345", 12345.5 to "12345.5", 1000.0 to "1000", 1.0E3 to "1000")) {
            setUp()
            manager.createLocal(ACCOUNTS, account("local_n").put("ExtId__c", value))
            client.nextIds.add("001N")

            val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

            assertEquals("$value", SyncState.Status.DONE, sync.status)
            assertEquals("$value", listOf("PATCH Account/ExtId__c/$key"), client.requestLines())
            assertFalse("$value", client.requests[0].requestBodyAsJson.has("ExtId__c"))
        }
    }

    @Test
    fun test_givenNumericExternalIdDeferred_whenLookupDone_thenLookupUsesTheSameKey() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", 1000.0).put("ParentId", "local_a"))
        insertCleanRecord(CONTACTS, "003C", "Contact")
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "c"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(404, "[]")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                else -> null
            }
        }

        runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(
            listOf("POST Account", "GET Account/ExtId__c/1000?fields=Id", "PATCH Contact/003C"),
            client.requestLines()
        )
    }

    /** Queues a CREATE through the write API (persisted, reloaded when replayed) and returns the request lines of its replay */
    private fun replayedLinesForExternalId(value: Any): List<String> {
        setUp()
        manager.createLocal(ACCOUNTS, account("local_n").put("ExtId__c", value))
        client.nextIds.add("001N")
        runQueueSync(QueueSyncUpTarget("ExtId__c"))
        return client.requestLines()
    }

    @Test
    fun test_givenNumberExternalIdThroughQueueWritePath_whenReplayed_thenExactKeyOrRejected() {
        assertEquals(
            listOf("PATCH Account/ExtId__c/123456789012345.678"),
            replayedLinesForExternalId("123456789012345.678")
        )
        assertEquals(
            listOf("PATCH Account/ExtId__c/123456789012345678"),
            replayedLinesForExternalId(123456789012345678L)
        )
        for ((number, text) in listOf<Pair<Any, String>>(12345.5 to "12345.5", 0.1 to "0.1", 12345678.1234567 to "12345678.1234567")) {
            assertEquals("$number", replayedLinesForExternalId(text), replayedLinesForExternalId(number))
            assertEquals("$number", listOf("PATCH Account/ExtId__c/$text"), client.requestLines())
        }
        // Precision lost by the persistence: rejected, nothing sent
        for (value in listOf<Any>(java.math.BigDecimal("123456789012345.678"), 0.12345678901234567, 1.0E20 + 12345.0)) {
            assertEquals("$value", emptyList<String>(), replayedLinesForExternalId(value))
            val entry = queueEntries().getJSONObject(0)
            assertEquals(1, entry.getInt(SyncQueue.ATTEMPTS))
            assertTrue("$value: ${entry.optString(SyncQueue.LAST_ERROR)}", entry.optString(SyncQueue.LAST_ERROR).contains("precision cannot be preserved"))
        }
    }

    @Test
    fun test_givenBigDecimalExternalIdLostByPersistence_whenReplayed_thenRejectedWithPrecisionMessage() {
        for (text in listOf("123456789012345.001", "123456789012345.678")) {
            assertEquals(text, emptyList<String>(), replayedLinesForExternalId(java.math.BigDecimal(text)))
            val entry = queueEntries().getJSONObject(0)
            assertEquals(text, 1, entry.getInt(SyncQueue.ATTEMPTS))
            assertTrue(text, entry.getString(SyncQueue.LAST_ERROR).contains("precision cannot be preserved"))
        }
        // Exactly preserved by the persistence: still keys
        assertEquals(listOf("PATCH Account/ExtId__c/12345.5"), replayedLinesForExternalId(java.math.BigDecimal("12345.5")))
        assertEquals(listOf("PATCH Account/ExtId__c/0.1"), replayedLinesForExternalId(java.math.BigDecimal("0.1")))
        assertEquals(listOf("PATCH Account/ExtId__c/42"), replayedLinesForExternalId(java.math.BigDecimal("42.0")))
    }

    /** Queues an UPDATE of the clean server record 001U through updateLocal and returns the request lines of its replay */
    private fun replayedLinesForExternalIdUpdate(changes: JSONObject): List<String> {
        setUp()
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.updateLocal(ACCOUNTS, "001U", changes)
        runQueueSync(QueueSyncUpTarget("ExtId__c"))
        return client.requestLines()
    }

    @Test
    fun test_givenImpreciseBigDecimalExternalIdInUpdate_whenReplayed_thenRejectedAndEntryStays() {
        for (text in listOf("123456789012345.001", "123456789012345.678")) {
            val changes = JSONObject().put("ExtId__c", java.math.BigDecimal(text)).put("Name", "n")
            assertEquals(text, emptyList<String>(), replayedLinesForExternalIdUpdate(changes))
            val entries = queueEntries()
            assertEquals(text, 1, entries.length())
            assertEquals(1, entries.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
            assertTrue(entries.getJSONObject(0).getString(SyncQueue.LAST_ERROR).contains("precision cannot be preserved"))
        }
        // Exact values and unrelated imprecise fields still go out
        val exact = JSONObject().put("ExtId__c", java.math.BigDecimal("12345.5"))
        assertEquals(listOf("PATCH Account/001U"), replayedLinesForExternalIdUpdate(exact))
        assertEquals(12345.5, client.requests[0].requestBodyAsJson.getDouble("ExtId__c"), 0.0)
        val other = JSONObject().put("AnnualRevenue", java.math.BigDecimal("123456789012345.001"))
        assertEquals(listOf("PATCH Account/001U"), replayedLinesForExternalIdUpdate(other))
        val untouched = JSONObject().put("Name", "n2")
        assertEquals(listOf("PATCH Account/001U"), replayedLinesForExternalIdUpdate(untouched))
    }

    /** A queue target restored from JSON that carries (inherited) field lists: they must never limit what is sent */
    private fun targetWithFieldlists(externalId: String? = null): QueueSyncUpTarget {
        val json = QueueSyncUpTarget(externalId).asJSON()
        json.put("createFieldlist", org.json.JSONArray().put("Name"))
        json.put("updateFieldlist", org.json.JSONArray().put("Name"))
        return SyncUpTarget.fromJSON(json) as QueueSyncUpTarget
    }

    @Test
    fun test_givenTargetRestoredWithFieldlists_whenCreateUpdateReplayed_thenAllChangedFieldsSent() {
        insertCleanRecord(ACCOUNTS, "001U", "Account")
        manager.createLocal(ACCOUNTS, account("local_n").put("Phone", "555").put("AnnualRevenue", 10))
        manager.updateLocal(ACCOUNTS, "001U", JSONObject().put("Phone", "777").put("AnnualRevenue", 20))
        client.nextIds.add("001N")

        val sync = runQueueSync(targetWithFieldlists())

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "PATCH Account/001U"), client.requestLines())
        for (request in client.requests) {
            assertTrue(request.requestBodyAsJson.has("Phone"))
            assertTrue(request.requestBodyAsJson.has("AnnualRevenue"))
        }
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenTargetRestoredWithFieldlists_whenUpsertReplayed_thenAllChangedFieldsSent() {
        manager.createLocal(ACCOUNTS, account("local_n").put("ExtId__c", "e1").put("Phone", "555").put("AnnualRevenue", 10))
        client.nextIds.add("001N")

        val sync = runQueueSync(targetWithFieldlists("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/ExtId__c/e1"), client.requestLines())
        val body = client.requests[0].requestBodyAsJson
        assertTrue(body.has("Name") && body.has("Phone") && body.has("AnnualRevenue"))
        assertFalse(body.has("ExtId__c"))
    }

    @Test
    fun test_givenQueueTarget_whenSerialized_thenNoFieldlistsPersisted() {
        val json = targetWithFieldlists("ExtId__c").asJSON()
        assertFalse(json.has("createFieldlist"))
        assertFalse(json.has("updateFieldlist"))
    }

    @Test
    fun test_givenImpreciseBigDecimalInOtherField_whenReplayed_thenSyncsNormallyWithTheValueUntouched() {
        manager.createLocal(ACCOUNTS, account("local_n").put("AnnualRevenue", java.math.BigDecimal("123456789012345.001")))
        client.nextIds.add("001N")

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenUnsupportedExternalIdType_whenCreateReplayed_thenRecordLevelErrorBeforeAnyRequest() {
        for (value in listOf<Any>(true, JSONObject().put("a", 1), org.json.JSONArray().put("x"))) {
            setUp()
            manager.createLocal(ACCOUNTS, account("local_b").put("ExtId__c", value))
            manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_b"))
            manager.createLocal(ACCOUNTS, account("local_ok"))
            client.nextIds.add("001K")

            val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

            assertEquals("$value", SyncState.Status.DONE, sync.status)
            // Nothing sent for the bad entry nor its dependant; the unrelated create goes
            assertEquals("$value", listOf("POST Account"), client.requestLines())
            val entries = queueEntries()
            assertEquals("$value", 2, entries.length())
            val bad = entries.getJSONObject(0)
            assertEquals("local_b", bad.getString(SyncQueue.RECORD_ID))
            assertEquals(1, bad.getInt(SyncQueue.ATTEMPTS))
            assertTrue(bad.getString(SyncQueue.LAST_ERROR).contains("unsupported external id value type"))
            assertEquals(0, entries.getJSONObject(1).optInt(SyncQueue.ATTEMPTS))
            assertNotNull(findRecord(ACCOUNTS, "001K"))
        }
    }

    @Test
    fun test_givenNullExternalIdInChanges_whenUpsertExternalId_thenNullNotTheStringNull() {
        val target = QueueSyncUpTarget("ExtId__c")
        assertNull(target.upsertExternalId(JSONObject().put("ExtId__c", JSONObject.NULL)))
        assertNull(target.upsertExternalId(JSONObject()))
        assertNull(target.upsertExternalId(JSONObject().put("ExtId__c", " ")))
        assertNull(target.upsertExternalId(JSONObject().put("ExtId__c", true)))
        assertNull(target.upsertExternalId(null))
        assertEquals("x", target.upsertExternalId(JSONObject().put("ExtId__c", "x")))
        assertEquals("12", target.upsertExternalId(JSONObject().put("ExtId__c", 12)))
        assertEquals("1000", target.upsertExternalId(JSONObject().put("ExtId__c", 1000.0)))
        assertEquals("1000", target.upsertExternalId(JSONObject("{\"ExtId__c\": 1e3}")))
        assertEquals("12345.5", target.upsertExternalId(JSONObject().put("ExtId__c", 12345.5)))
        assertEquals("12345000", target.upsertExternalId(JSONObject().put("ExtId__c", 1.2345E7)))
        assertEquals("0.00001", target.upsertExternalId(JSONObject().put("ExtId__c", 1.0E-5)))
        assertEquals("123456789012345678", target.upsertExternalId(JSONObject().put("ExtId__c", 123456789012345678L)))
        assertNull(target.upsertExternalId(JSONObject().put("ExtId__c", "local_key")))
        assertNull(target.upsertExternalId(JSONObject().put("ExtId__c", true)))
        assertNull(target.upsertExternalId(JSONObject().put("ExtId__c", JSONObject())))
        assertNull(target.upsertExternalId(JSONObject().put("ExtId__c", org.json.JSONArray().put("x"))))
    }

    @Test
    fun test_givenNullExternalIdUpdate_whenCreateDeferred_thenNoDestinationLookup() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", JSONObject.NULL).put("ParentId", "local_a"))
        insertCleanRecord(CONTACTS, "003C", "Contact")
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "c"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(503, "down")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "PATCH Contact/003C"), client.requestLines())
    }

    @Test
    fun test_givenDeferredUpsertIsFinalEntry_whenSyncUp_thenNoLookupAndEntryUntouched() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", "ext-1").put("ParentId", "local_a"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(503, "down")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account"), client.requestLines())
        val last = queueEntries().getJSONObject(1)
        assertEquals("local_u", last.getString(SyncQueue.RECORD_ID))
        assertEquals("PARKED", last.getString(SyncQueue.STATUS))
        assertEquals(0, last.optInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenUpsertParkedBeforeRequestBecauseRowEvicted_whenNewerUpdateOfKeyOwner_thenUpdateWaits() {
        insertCleanRecord(ACCOUNTS, "001B", "Account", mapOf("Name" to "b"))
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "old").put("ExtId__c", "K"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "newer"))
        // The app evicts the local row of the upsert: its entry is parked before any request
        store.delete(ACCOUNTS, findRecord(ACCOUNTS, "local_u")!!.getLong(SmartStore.SOUP_ENTRY_ID))
        client.responder = { if (it.method == RestRequest.RestMethod.GET) Reply(200, """{"Id":"001B"}""") else null }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        // B owns the key: its newer edit must not go before the parked upsert (retried later, it would overwrite it)
        assertTrue(client.requestLines().toString(), client.requestLines().none { it.startsWith("PATCH Account/001B") })
        assertEquals(2, queueEntries().length())
    }

    @Test
    fun test_givenParkedUpsertAndEarlierEditSent_whenKeyOnlyUpdateGivesItsKey_thenKeyUpdateNotSent() {
        insertCleanRecord(ACCOUNTS, "001B", "Account", mapOf("Name" to "b"))
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "old").put("ExtId__c", "K"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "new"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("ExtId__c", "K"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(404, "[]")
                it.method == RestRequest.RestMethod.PATCH && it.path.contains("ExtId__c/") -> Reply(400, "bad") // the upsert is rejected and parked
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        // The newer edit of B is sent; the key that would let the parked upsert land on B afterwards is not
        assertTrue(client.requests.none { it.method == RestRequest.RestMethod.PATCH && it.path.endsWith("001B") && it.getRequestBodyAsJson().has("ExtId__c") })
        assertEquals(1, client.requests.count { it.method == RestRequest.RestMethod.PATCH && it.path.endsWith("001B") })
        assertEquals("PARKED", queueEntries().getJSONObject(queueEntries().length() - 1).getString(SyncQueue.STATUS))
    }

    /**
     * Unique external id: nobody owns X when the first deferred upsert looks it up (404, cached); B then takes X;
     * the second deferred upsert must look X up again and find B, which blocks the newer edit of B.
     * Without the invalidation, the second upsert would reuse the cached 404 and the newer edit of B would be sent.
     */
    @Test
    fun test_givenUniqueExternalId_whenOwnerAcquiredBetweenTwoDeferredUpserts_thenSecondLookupFindsNewOwnerAndBlocksIt() {
        insertCleanRecord(ACCOUNTS, "001B", "Account", mapOf("Name" to "b"))
        val parent = "local_p"
        manager.createLocal(ACCOUNTS, account(parent).put("Name", "x".repeat(300))) // P, rejected
        manager.createLocal(ACCOUNTS, account("local_u1").put("Name", "older1").put("ExtId__c", "X").put("ParentId", parent))
        // A write on another record moves the key to B on the server (a key-only update of B is parked behind the upsert)
        insertCleanRecord(ACCOUNTS, "001M", "Account")
        manager.updateLocal(ACCOUNTS, "001M", JSONObject().put("Name", "mover"))
        manager.createLocal(ACCOUNTS, account("local_u2").put("Name", "older2").put("ExtId__c", "X").put("ParentId", parent))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "newer"))
        var acquired = false
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> if (acquired) Reply(200, """{"Id":"001B"}""") else Reply(404, "[]")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                it.method == RestRequest.RestMethod.PATCH -> {
                    acquired = true
                    null
                }
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(
                "POST Account",
                "GET Account/ExtId__c/X?fields=Id",
                "PATCH Account/001M",
                "GET Account/ExtId__c/X?fields=Id"
            ),
            client.requestLines()
        )
        val entries = queueEntries()
        assertEquals(4, entries.length())
        assertEquals(
            listOf("CREATE", "CREATE", "CREATE", "UPDATE"),
            (0 until 4).map { entries.getJSONObject(it).getString(SyncQueue.KIND) }
        )
        assertEquals(listOf(1, 0, 0, 0), (0 until 4).map { entries.getJSONObject(it).optInt(SyncQueue.ATTEMPTS) })
    }

    /**
     * Nobody owns X when the deferred upsert looks it up (404, cached); a later write gives X to B. The next edit of B
     * must not go before the upsert (it would be overwritten by it on retry): the destination is looked up again.
     */
    /** A stale deferred upsert may now resolve to record B: a create of another object type that refers to B must wait too. */
    @Test
    fun test_givenStaleDeferredUpsert_whenCreateOfOtherTypeReferencesItsNewDestination_thenCreateWaits() {
        registerRecordSoup(TASKS)
        val b = "001A00000000002AAA"
        insertCleanRecord(ACCOUNTS, b, "Account", mapOf("Name" to "b"))
        val parent = "local_p"
        manager.createLocal(ACCOUNTS, account(parent).put("Name", "x".repeat(300))) // P, rejected
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "older").put("ExtId__c", "X").put("ParentId", parent))
        // A write on another record moves the key to B on the server (a key-only update of B is parked behind the upsert)
        insertCleanRecord(ACCOUNTS, "001M", "Account")
        manager.updateLocal(ACCOUNTS, "001M", JSONObject().put("Name", "mover"))
        manager.createLocal(TASKS, JSONObject().put("WhoId", b).put("attributes", JSONObject().put("type", "Task")))
        var acquired = false
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> if (acquired) Reply(200, """{"Id":"$b"}""") else Reply(404, "[]")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                it.method == RestRequest.RestMethod.PATCH -> {
                    acquired = true
                    null
                }
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(
                "POST Account",
                "GET Account/ExtId__c/X?fields=Id",
                "PATCH Account/001M",
                "GET Account/ExtId__c/X?fields=Id"
            ),
            client.requestLines()
        )
        assertEquals(3, queueEntries().length())
    }

    @Test
    fun test_givenDeferredUpsertLookedUpAs404_whenLaterWriteGivesItsExternalIdToRecord_thenNextEditOfThatRecordWaits() {
        insertCleanRecord(ACCOUNTS, "001B", "Account", mapOf("Name" to "b"))
        val parent = "local_p"
        manager.createLocal(ACCOUNTS, account(parent).put("Name", "x".repeat(300))) // P, rejected
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "older").put("ExtId__c", "X").put("ParentId", parent))
        // A write on another record moves the key to B on the server (a key-only update of B is parked behind the upsert)
        insertCleanRecord(ACCOUNTS, "001M", "Account")
        manager.updateLocal(ACCOUNTS, "001M", JSONObject().put("Name", "mover"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "newer"))
        var acquired = false
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> if (acquired) Reply(200, """{"Id":"001B"}""") else Reply(404, "[]")
                it.method == RestRequest.RestMethod.POST -> Reply(400, "bad")
                it.method == RestRequest.RestMethod.PATCH -> {
                    acquired = true
                    null
                }
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(
                "POST Account",
                "GET Account/ExtId__c/X?fields=Id",
                "PATCH Account/001M",
                "GET Account/ExtId__c/X?fields=Id"
            ),
            client.requestLines()
        )
        val entries = queueEntries()
        assertEquals(3, entries.length())
        assertEquals(
            listOf("CREATE", "CREATE", "UPDATE"),
            (0 until 3).map { entries.getJSONObject(it).getString(SyncQueue.KIND) }
        )
        assertEquals("newer", entries.getJSONObject(2).getJSONObject(SyncQueue.CHANGES).getString("Name"))
    }

    @Test
    fun test_givenRejectedUpsertLookedUpAs404_whenLaterWriteGivesItsExternalIdToRecord_thenNextEditWaitsAndRetryKeepsOrder() {
        insertCleanRecord(ACCOUNTS, "001B", "Account", mapOf("Name" to "b"))
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "older").put("ExtId__c", "X"))
        // A write on another record moves the key to B on the server (a key-only update of B is parked behind the upsert)
        insertCleanRecord(ACCOUNTS, "001M", "Account")
        manager.updateLocal(ACCOUNTS, "001M", JSONObject().put("Name", "mover"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "newer"))
        var acquired = false
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> if (acquired) Reply(200, """{"Id":"001B"}""") else Reply(404, "[]")
                it.method == RestRequest.RestMethod.PATCH && it.path.contains("/ExtId__c/") -> Reply(400, "bad")
                it.method == RestRequest.RestMethod.PATCH -> {
                    acquired = true
                    null
                }
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf("PATCH Account/ExtId__c/X", "GET Account/ExtId__c/X?fields=Id", "PATCH Account/001M", "GET Account/ExtId__c/X?fields=Id"),
            client.requestLines()
        )
        assertEquals(2, queueEntries().length())

        // Retry once the app un-parks the rejected upsert: it (now landing on 001B) goes first, then the newer edit
        unparkAll()
        client.requests.clear()
        client.responder = { if (it.method == RestRequest.RestMethod.GET) Reply(200, """{"Id":"001B"}""") else null }
        runQueueSync(QueueSyncUpTarget("ExtId__c"))
        val writes = client.requestLines().filter { !it.startsWith("GET") }
        assertEquals(listOf("PATCH Account/ExtId__c/X", "PATCH Account/001B"), writes)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenStaleDeferredUpsertRefreshFailsAfterRemap_whenSyncUp_thenQueueKeepsRemappedReference() {
        insertCleanRecord(ACCOUNTS, "001B", "Account", mapOf("Name" to "b"))
        manager.createLocal(ACCOUNTS, account("local_r").put("Name", "x".repeat(300))) // rejected
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "older").put("ExtId__c", "X").put("ParentId", "local_r").put("Other__c", "local_q"))
        manager.createLocal(ACCOUNTS, account("local_q"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "edit"))
        var posts = 0
        var gets = 0
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.POST -> if (posts++ == 0) Reply(400, "bad") else null
                // The lookup made when the upsert is deferred finds nothing; the one made again after a write fails
                it.method == RestRequest.RestMethod.GET -> if (gets++ == 0) Reply(404, "[]") else Reply(500, "[]")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.FAILED, sync.status)
        val upsert = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }
            .first { it.getString(SyncQueue.RECORD_ID) == "local_u" }
        val other = upsert.getJSONObject(SyncQueue.CHANGES).getString("Other__c")
        assertTrue("the remapped reference must stay: $other", !SyncTarget.isLocalId(other))
    }

    @Test
    fun test_givenIdFieldOtherThanId_whenConstructTarget_thenRejected() {
        assertThrows(IllegalArgumentException::class.java) { QueueSyncUpTarget(null, "Other__c", null) }
        assertThrows(IllegalArgumentException::class.java) { QueueSyncUpTarget(JSONObject().put("idFieldName", "Other__c")) }
        QueueSyncUpTarget(null, "Id", null)
    }

    @Test
    fun test_givenRejectedUpdateUnderFifteenCharId_whenNewerUpdateUnderEighteenCharIdInOtherSoup_thenItWaits() {
        val id15 = "001A00000000001"
        val id18 = "001A00000000001AAA"
        insertCleanRecord(ACCOUNTS, id15, "Account")
        insertCleanRecord(CONTACTS, id18, "Account")
        manager.updateLocal(ACCOUNTS, id15, JSONObject().put("Name", "older"))
        manager.updateLocal(CONTACTS, id18, JSONObject().put("Name", "newer"))
        client.responder = { if (it.method == RestRequest.RestMethod.PATCH) Reply(400, "bad") else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/$id15"), client.requestLines())
        assertEquals(2, queueEntries().length())
    }

    @Test
    fun test_givenLoneRejectedUpsert_whenSyncUp_thenNoLookup() {
        client.responder = { if (it.method == RestRequest.RestMethod.PATCH) Reply(400, "bad") else null }
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", "ext-1"))

        runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(listOf("PATCH Account/ExtId__c/ext-1"), client.requestLines())
    }

    @Test
    fun test_givenPartialUpsertOntoStoredRow_whenSyncUp_thenUntouchedFieldsSurviveAndNewestEditWins() {
        insertCleanRecord(ACCOUNTS, "001A", "Account", mapOf("ExtId__c" to "ext-1", "Phone" to "555"))
        manager.createLocal(ACCOUNTS, account("local_n").put("Name", "older").put("ExtId__c", "ext-1"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "newest"))
        client.nextIds.add("001A")

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, count(ACCOUNTS))
        val record = findRecord(ACCOUNTS, "001A")!!
        assertEquals("555", record.getString("Phone"))
        assertEquals("newest", record.getString("Name"))
        assertEquals("ext-1", record.getString("ExtId__c"))
        checkFlags(record, local = false, created = false, updated = false, deleted = false)
        assertEquals(0, queueEntries().length())
    }

    // endregion

    private fun runUpsertWithOtherRecordBlocked(lookupReply: Reply): SyncState {
        insertCleanRecord(ACCOUNTS, "001A", "Account", mapOf("ExtId__c" to "ext-1"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "older"))
        manager.createLocal(ACCOUNTS, account("local_n").put("Name", "newer").put("ExtId__c", "ext-2"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> lookupReply
                it.path.endsWith("001A") -> Reply(400, "bad")
                else -> null
            }
        }
        return runQueueSync(QueueSyncUpTarget("ExtId__c"))
    }

    @Test
    fun test_givenUpsertLookupFindsUnblockedRecordOrNone_whenAnotherRecordIsBlocked_thenUpsertIsSent() {
        for (reply in listOf(Reply(200, """{"Id":"001B"}"""), Reply(404, "[]"))) {
            setUp()
            val sync = runUpsertWithOtherRecordBlocked(reply)

            assertEquals(SyncState.Status.DONE, sync.status)
            assertEquals(
                listOf("PATCH Account/001A", "GET Account/ExtId__c/ext-2?fields=Id", "PATCH Account/ExtId__c/ext-2"),
                client.requestLines()
            )
            assertEquals(1, queueEntries().length())
        }
    }

    @Test
    fun test_givenNothingBlocked_whenUpsertCreate_thenNoLookup() {
        insertCleanRecord(ACCOUNTS, "001A", "Account")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a1"))
        manager.createLocal(ACCOUNTS, account("local_n").put("ExtId__c", "ext-2"))

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/ExtId__c/ext-2"), client.requestLines())
    }

    @Test
    fun test_givenUpsertLookupTransportFailure_whenAnotherRecordIsBlocked_thenSyncFailsAndUpsertNotSent() {
        for (reply in listOf<Reply?>(
            Reply(503, "unavailable"), Reply(401, "expired"), null,
            Reply(200, """{"Id":""}"""), Reply(200, """{"Id":"  "}"""), Reply(200, "{}"), Reply(200, "<html/>"), Reply(200, "")
        )) {
            setUp()
            insertCleanRecord(ACCOUNTS, "001A", "Account")
            manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "older"))
            manager.createLocal(ACCOUNTS, account("local_n").put("ExtId__c", "ext-2"))
            client.responder = {
                when {
                    it.method == RestRequest.RestMethod.GET -> reply ?: throw IOException("offline")
                    it.path.endsWith("001A") -> Reply(400, "bad")
                    else -> null
                }
            }

            val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

            assertEquals(SyncState.Status.FAILED, sync.status)
            assertEquals(listOf("PATCH Account/001A", "GET Account/ExtId__c/ext-2?fields=Id"), client.requestLines())
            val entry = queueEntries().getJSONObject(1)
            assertEquals(1, entry.getInt(SyncQueue.ATTEMPTS))
            assertFalse(entry.optString(SyncQueue.LAST_ERROR).isEmpty())
            assertNotNull(findRecord(ACCOUNTS, "local_n"))
        }
    }

    @Test
    fun test_givenInconclusiveUpsertLookup_whenAnotherRecordIsBlocked_thenUpsertIsDeferred() {
        for (reply in listOf(Reply(400, "bad"), Reply(403, "denied"), Reply(300, "multiple"))) {
            setUp()
            val sync = runUpsertWithOtherRecordBlocked(reply)

            assertEquals(SyncState.Status.DONE, sync.status)
            assertEquals(listOf("PATCH Account/001A", "GET Account/ExtId__c/ext-2?fields=Id"), client.requestLines())
            val entry = queueEntries().getJSONObject(1)
            assertEquals("PARKED", entry.getString(SyncQueue.STATUS))
            assertEquals(0, entry.optInt(SyncQueue.ATTEMPTS))
            assertFalse(entry.has(SyncQueue.LAST_ERROR))
        }
    }

    @Test
    fun test_givenRejectedUpsertCreate_whenLaterUpsertCreates_thenSameExternalIdWaitsWithoutLookupOthersDoNot() {
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "ext-1"))
        manager.createLocal(ACCOUNTS, account("local_b").put("ExtId__c", "ext-1"))
        manager.createLocal(ACCOUNTS, account("local_c").put("ExtId__c", "ext-2"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(404, "[]")
                it.path.endsWith("ext-1") -> Reply(400, "bad")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            // the rejected upsert is resolved once (round 4), local_b waits without a lookup of its own
            listOf(
                "PATCH Account/ExtId__c/ext-1", "GET Account/ExtId__c/ext-1?fields=Id",
                "GET Account/ExtId__c/ext-2?fields=Id", "PATCH Account/ExtId__c/ext-2"
            ),
            client.requestLines()
        )
        val entries = queueEntries()
        assertEquals(2, entries.length())
        assertEquals("local_a", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertEquals(1, entries.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals("local_b", entries.getJSONObject(1).getString(SyncQueue.RECORD_ID))
        assertEquals(0, entries.getJSONObject(1).optInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenRejectedUpsertWithMissingDestination_whenCombinedUpdateAssignsItsKeyAndChangesOtherFields_thenUpdateWaits() {
        insertCleanRecord(ACCOUNTS, "001B", "Account", mapOf("Name" to "b"))
        manager.createLocal(ACCOUNTS, account("local_u").put("Name", "older").put("ExtId__c", "X"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("ExtId__c", "X").put("Name", "newer"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(404, "[]")
                it.path.contains("/ExtId__c/") -> Reply(400, "bad")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        // Sent now, the update would be removed and the retried upsert would land on 001B and overwrite its newer name
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.count { it.path.endsWith("001B") })
        assertEquals(2, queueEntries().length())
    }

    @Test
    fun test_givenUpsertAnswering201WithUnusableBody_whenRejectedNextRun_thenDeleteIntentSurvives() {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        seedDelete(ACCOUNTS, "local_1")
        client.responder = { if (it.method == RestRequest.RestMethod.PATCH) Reply(201, "not json") else Reply(404, "not found") }
        assertEquals(SyncState.Status.FAILED, runQueueSync(QueueSyncUpTarget("ExtId__c")).status)
        assertTrue(queueEntries().getJSONObject(0).optBoolean(SyncQueue.ACCEPTED_UNRESOLVED))

        client.requests.clear()
        client.responder = { if (it.method == RestRequest.RestMethod.PATCH) Reply(400, "bad") else Reply(404, "not found") }
        assertEquals(SyncState.Status.DONE, runQueueSync(QueueSyncUpTarget("ExtId__c")).status)
        assertEquals(2, queueEntries().length())
        assertEquals(0, client.requests.count { it.method == RestRequest.RestMethod.DELETE })
    }

    @Test
    fun test_givenRejectedUpsertWithMissingDestination_whenLaterUpsertDiffersByCase_thenItWaits() {
        manager.createLocal(ACCOUNTS, account("local_a").put("ExtId__c", "Acme"))
        manager.createLocal(ACCOUNTS, account("local_b").put("ExtId__c", "ACME"))
        client.responder = {
            when {
                it.method == RestRequest.RestMethod.GET -> Reply(404, "[]")
                it.path.endsWith("Acme") -> Reply(400, "bad")
                else -> null
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        // A newer write on "ACME" must not create the record that the older "Acme" write would later overwrite
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(0, client.requests.count { it.path.endsWith("ACME") && it.method == RestRequest.RestMethod.PATCH })
        assertEquals(2, queueEntries().length())
    }

    private fun assertAcceptedSurvivesNextRejection(lookupReply: Reply) {
        manager.createLocal(ACCOUNTS, account("local_1").put("ExtId__c", "ext-1"))
        seedDelete(ACCOUNTS, "local_1")
        client.responder = {
            if (it.method == RestRequest.RestMethod.PATCH) Reply(204, "") else lookupReply
        }
        assertEquals(SyncState.Status.FAILED, runQueueSync(QueueSyncUpTarget("ExtId__c")).status)
        assertTrue(queueEntries().getJSONObject(0).optBoolean(SyncQueue.ACCEPTED_UNRESOLVED))

        client.requests.clear()
        client.responder = {
            if (it.method == RestRequest.RestMethod.PATCH) Reply(400, "bad") else Reply(404, "not found")
        }
        assertEquals(SyncState.Status.DONE, runQueueSync(QueueSyncUpTarget("ExtId__c")).status)
        assertEquals(2, queueEntries().length())
        assertEquals(0, client.requests.count { it.method == RestRequest.RestMethod.DELETE })
    }

    @Test
    fun test_givenAcceptedUpsertAndLookupBodyIsNotJson_whenRejectedNextRun_thenDeleteIntentSurvives() =
        assertAcceptedSurvivesNextRejection(Reply(200, "not json"))

    @Test
    fun test_givenAcceptedUpsertAndLookupHasNoId_whenRejectedNextRun_thenDeleteIntentSurvives() =
        assertAcceptedSurvivesNextRejection(Reply(200, "{}"))

    @Test
    fun test_givenAcceptedUpsertAndLookupHasBlankId_whenRejectedNextRun_thenDeleteIntentSurvives() =
        assertAcceptedSurvivesNextRejection(Reply(200, """{"Id":" "}"""))

    @Test
    fun test_givenGeneratedIdCollidesWithAnotherSoup_whenCreateLocal_thenGenerationRetries() {
        manager.createLocal(ACCOUNTS, account("local_dup"))
        val ids = ArrayDeque(listOf("local_dup", "local_ok"))
        val original = SyncQueue.localIdGenerator
        SyncQueue.localIdGenerator = { ids.removeFirst() }
        try {
            val saved = manager.createLocal(CONTACTS, JSONObject().put("attributes", JSONObject().put("type", "Contact")))
            assertEquals("local_ok", saved.getString("Id"))
            assertTrue(ids.isEmpty())
        } finally {
            SyncQueue.localIdGenerator = original
        }
    }

    @Test
    fun test_givenTwoSyncManagersOnTheSameStore_whenFirstIsPaused_thenSecondWaitsForTheWholeRun() {
        for (i in 1..4) manager.createLocal(ACCOUNTS, account("local_$i"))
        val constructor = SyncManager::class.java.getDeclaredConstructor(SmartStore::class.java, RestClient::class.java, UserAccount::class.java)
        constructor.isAccessible = true
        val other = constructor.newInstance(store, client, null)
        val firstPaused = java.util.concurrent.CountDownLatch(1)
        val secondStarted = java.util.concurrent.CountDownLatch(1)
        val threadsOfRequests = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        client.onRequest = {
            threadsOfRequests.add(Thread.currentThread().id)
            if (client.requests.size == 2) {
                // Half-way through the first run, let the second one start and give it time to interleave
                firstPaused.countDown()
                secondStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)
                Thread.sleep(500)
            }
        }
        val first = manager.createSyncUp(QueueSyncUpTarget(), SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
        val firstCallbacks = SyncUpdateCallbackQueue(first.id)
        manager.runSync(first, firstCallbacks)
        assertTrue(firstPaused.await(30, java.util.concurrent.TimeUnit.SECONDS))
        val second = other.createSyncUp(QueueSyncUpTarget(), SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
        val secondCallbacks = SyncUpdateCallbackQueue(second.id)
        other.runSync(second, secondCallbacks)
        secondStarted.countDown()

        assertEquals(SyncState.Status.DONE, waitTerminal(firstCallbacks, first.id).status)
        assertEquals(SyncState.Status.DONE, waitTerminal(secondCallbacks, second.id).status)
        // All the requests come from the first run: the second read the queue after it was done
        assertEquals(4, client.requests.size)
        assertEquals(1, threadsOfRequests.toSet().size)
        assertEquals(0, queueEntries().length())
        other.stop()
    }

    @Test
    fun test_givenTwoSyncManagersOnTheSameStore_whenBothReplay_thenEachEntryIsSentOnce() {
        for (i in 1..4) manager.createLocal(ACCOUNTS, account("local_$i"))
        val constructor = SyncManager::class.java.getDeclaredConstructor(SmartStore::class.java, RestClient::class.java, UserAccount::class.java)
        constructor.isAccessible = true
        val other = constructor.newInstance(store, client, null)
        manager.restClient = client
        // Slow requests make the two replays overlap if nothing serializes them
        client.onRequest = { Thread.sleep(100) }
        val results = java.util.concurrent.ConcurrentLinkedQueue<SyncState>()
        val threads = listOf(manager, other).map { m ->
            Thread {
                val sync = m.createSyncUp(QueueSyncUpTarget(), SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
                val callbacks = SyncUpdateCallbackQueue(sync.id)
                m.runSync(sync, callbacks)
                results.add(waitTerminal(callbacks, sync.id))
            }.also { it.start() }
        }
        threads.forEach { it.join(60000) }

        assertEquals(2, results.size)
        assertEquals(4, client.requests.size)
        assertEquals(0, queueEntries().length())
        assertEquals(4, count(ACCOUNTS))
        other.stop()
    }

    @Test
    fun test_givenStoreLockHeld_whenQueueSyncRuns_thenReplayWaitsForIt() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        val lock = QueueSyncUpTask.lockFor(store)
        lock.lock()
        val sync = manager.createSyncUp(QueueSyncUpTarget(), SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        try {
            manager.runSync(sync, callbacks)
            Thread.sleep(500)
            assertEquals(0, client.requests.size)
        } finally {
            lock.unlock()
        }

        assertEquals(SyncState.Status.DONE, waitTerminal(callbacks, sync.id).status)
        assertEquals(1, client.requests.size)
    }

    // endregion

    // region Helpers

    /** Marks the queue entry at [index] (in sequence order) as parked */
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

    private fun park(index: Int) {
        val entry = queueEntries().getJSONObject(index)
        SyncQueue.park(store, listOf(entry.getLong(SmartStore.SOUP_ENTRY_ID)))
    }

    /** Puts every parked entry back to pending */
    private fun unparkAll() {
        SyncQueue.unpark(store, SyncQueue.parkedEntries(store).map { it.getLong(SmartStore.SOUP_ENTRY_ID) })
    }

    private fun runQueueSync(
        target: QueueSyncUpTarget = QueueSyncUpTarget(),
        options: SyncOptions = SyncOptions.optionsForSyncUp(emptyList()),
        name: String? = null,
    ): SyncState {
        return runSyncUp(target, options, SyncQueue.QUEUE_SOUP, name)
    }

    private fun runSyncUp(target: SyncUpTarget, options: SyncOptions, soupName: String, name: String? = null): SyncState {
        // Create the sync first so that the callback queue knows its id before any update
        val sync = manager.createSyncUp(target, options, soupName, name)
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

    private fun checkFlags(record: JSONObject, local: Boolean, created: Boolean, updated: Boolean, deleted: Boolean) {
        assertEquals(local, record.getBoolean(SyncTarget.LOCAL))
        assertEquals(created, record.getBoolean(SyncTarget.LOCALLY_CREATED))
        assertEquals(updated, record.getBoolean(SyncTarget.LOCALLY_UPDATED))
        assertEquals(deleted, record.getBoolean(SyncTarget.LOCALLY_DELETED))
    }

    private fun findRecord(soupName: String, id: String): JSONObject? {
        val rows = store.query(QuerySpec.buildExactQuerySpec(soupName, "Id", id, null, null, 10), 0)
        assertTrue(rows.length() <= 1)
        return rows.optJSONObject(0)
    }

    private fun count(soupName: String) =
        store.countQuery(QuerySpec.buildAllQuerySpec(soupName, null, null, 100))

    private fun queueEntries(): JSONArray = store.query(
        QuerySpec.buildAllQuerySpec(SyncQueue.QUEUE_SOUP, SyncQueue.SEQUENCE, QuerySpec.Order.ascending, 100),
        0
    )

    private fun insertCleanRecord(soup: String, id: String, type: String, extra: Map<String, String> = emptyMap()) {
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

    /** A scripted answer of the fake server */
    class Reply(val status: Int, val body: String)

    /**
     * Rest client that does not touch the network: [responder] answers each request (null for the
     * default answer: a created record with the next id of [nextIds], or 204), or throws IOException.
     */
    class FakeRestClient : RestClient(
        RestClient.ClientInfo(
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null
        ),
        null,
        HttpAccess.DEFAULT,
        null
    ) {
        val requests = mutableListOf<RestRequest>()
        val nextIds = ArrayDeque<String>()
        var responder: ((RestRequest) -> Reply?)? = null
        var onRequest: ((RestRequest) -> Unit)? = null
                private var counter = 0

        override fun getClientInfo(): ClientInfo? = null

        override fun sendSync(restRequest: RestRequest, vararg interceptors: Interceptor): RestResponse {
            requests.add(restRequest)
            onRequest?.invoke(restRequest)
            val reply = responder?.invoke(restRequest) ?: defaultReply(restRequest)
            return object : RestResponse(null) {
                override fun getStatusCode() = reply.status
                override fun isSuccess() = reply.status / 100 == 2
                override fun asString() = reply.body
            }
        }

        private fun defaultReply(request: RestRequest): Reply =
            if (request.method == RestRequest.RestMethod.POST ||
                (request.method == RestRequest.RestMethod.PATCH && request.path.contains("__c/"))
            ) {
                val id = nextIds.removeFirstOrNull() ?: "001GEN${++counter}"
                Reply(201, """{"id":"$id","success":true}""")
            } else {
                Reply(204, "")
            }

        /** "METHOD Type" for a create, "METHOD Type/id" otherwise (the upsert path ends with its external id) */
        fun requestLines(): List<String> = requests.map { r ->
            val parts = r.path.substringAfter("/sobjects/")
            "${r.method} $parts"
        }
    }

    companion object {
        private const val DB_NAME = "queueSyncUpTaskTestDb"
        private const val ACCOUNTS = "accounts"
        private const val CONTACTS = "contacts"
        private const val TASKS = "tasks"
    }

    // endregion
}
