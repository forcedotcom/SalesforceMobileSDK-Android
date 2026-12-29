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
import com.salesforce.androidsdk.mobilesync.util.LocalParent
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget.PermanentErrorPolicy
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.target.SyncUpTarget
import com.salesforce.androidsdk.mobilesync.util.SyncOptions
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.mobilesync.util.SyncState.MergeMode
import com.salesforce.androidsdk.mobilesync.util.SyncUpdateCallbackQueue
import com.salesforce.androidsdk.rest.RestRequest
import com.salesforce.androidsdk.smartstore.store.IndexSpec
import com.salesforce.androidsdk.smartstore.store.QuerySpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Batched replay of the sync-up change queue: consecutive independent entries are sent in one Composite request, the
 * conflict checks of a batch in another one. The fake client answers Composite requests sub-request by sub-request.
 */
@RunWith(AndroidJUnit4::class)
class QueueBatchedReplayTest {

    private lateinit var store: SmartStore
    private lateinit var manager: SyncManager
    private lateinit var client: FakeRestClient

    /** Every request received, in order: the sub-requests of a Composite request together, a single request alone as `single ...` */
    private val calls = mutableListOf<List<String>>()
    private var sub: (method: String, url: String, body: JSONObject?) -> Reply = { method, _, _ -> defaultSub(method) }
    private var envelope: ((JSONArray) -> Reply?)? = null
    private var createCounter = 0

    @Before
    fun setUp() {
        QueueSyncUpTarget.defaultMaxBatchSize = QueueSyncUpTarget.MAX_BATCH_SIZE
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
        store = MobileSyncSDKManager.getInstance().getGlobalSmartStore(DB_NAME)
        manager = SyncManager.getInstance(null, null, store)
        client = FakeRestClient()
        manager.restClient = client
        client.responder = ::answer
        registerRecordSoup(ACCOUNTS)
        registerRecordSoup(CONTACTS)
    }

    @After
    fun tearDown() {
        QueueSyncUpTask.afterBatchBuilt = null
        QueueSyncUpTask.afterQueueRead = null
        QueueSyncUpTask.beforeRowRemapWrite = null
        QueueSyncUpTask.beforeAcceptanceWrite = null
        QueueSyncUpTask.beforeLookupOutcomeWrite = null
        QueueSyncUpTarget.defaultMaxBatchSize = QueueSyncUpTarget.MAX_BATCH_SIZE
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
    }

    // region maxBatchSize

    @Test
    fun test_givenNoMaxBatchSize_whenTargetCreated_thenDefaultIs25AndValueIsClamped() {
        assertEquals(25, QueueSyncUpTarget().maxBatchSize)
        assertEquals(1, QueueSyncUpTarget(maxBatchSize = 0).maxBatchSize)
        assertEquals(1, QueueSyncUpTarget(maxBatchSize = -5).maxBatchSize)
        assertEquals(25, QueueSyncUpTarget(maxBatchSize = 100).maxBatchSize)
        assertEquals(7, QueueSyncUpTarget(maxBatchSize = 7).maxBatchSize)
    }

    @Test
    fun test_givenMaxBatchSize_whenTargetSerialized_thenJsonRoundTrips() {
        val json = QueueSyncUpTarget(maxBatchSize = 7).asJSON()
        assertEquals(7, json.getInt("maxBatchSize"))
        assertEquals(7, QueueSyncUpTarget(json).maxBatchSize)
        json.remove("maxBatchSize")
        assertEquals(25, QueueSyncUpTarget(json).maxBatchSize)
        assertEquals(25, QueueSyncUpTarget(json.put("maxBatchSize", 99)).maxBatchSize)
        assertEquals(1, QueueSyncUpTarget(json.put("maxBatchSize", 0)).maxBatchSize)
        assertEquals(25, QueueSyncUpTarget(json.put("maxBatchSize", "many")).maxBatchSize)
        // A value that is not an integer is not truncated
        assertEquals(25, QueueSyncUpTarget(json.put("maxBatchSize", 2.7)).maxBatchSize)
        assertEquals(7, QueueSyncUpTarget(json.put("maxBatchSize", 7.0)).maxBatchSize)
        assertEquals(25, QueueSyncUpTarget(json.put("maxBatchSize", true)).maxBatchSize)
        assertEquals(25, QueueSyncUpTarget(json.put("maxBatchSize", false)).maxBatchSize)
        assertEquals(1, QueueSyncUpTarget(json.put("maxBatchSize", -3)).maxBatchSize)
        assertEquals(25, QueueSyncUpTarget(json.put("maxBatchSize", 1000)).maxBatchSize)
    }

    @Test
    fun test_givenMaxBatchSizeOf1_whenSyncUp_thenSingleRequests() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)

        val sync = runQueueSync(QueueSyncUpTarget(maxBatchSize = 1))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(single("PATCH Account/001A"), single("PATCH Account/001B"), single("PATCH Account/001C")), calls)
    }

    @Test
    fun test_givenSubclassOverridingUpdateOnServerWithMaxBatchSize1_whenSyncUp_thenOverrideCalledForEveryEntry() {
        OverridingTarget.updates.clear()
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)

        val sync = runQueueSync(OverridingTarget(JSONObject().put("maxBatchSize", 1)))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("001A", "001B", "001C"), OverridingTarget.updates)
        assertEquals(listOf(single("PATCH Account/001A"), single("PATCH Account/001B"), single("PATCH Account/001C")), calls)
    }

    // endregion

    // region Batches

    @Test
    fun test_givenThreeIndependentUpdatesWithoutLocalDate_whenSyncUp_thenOneCompositeWithThreePatches() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(listOf("PATCH Account/001A", "PATCH Account/001B", "PATCH Account/001C")), calls)
        assertEquals(0, queueEntries().length())
        for (id in listOf("001A", "001B", "001C")) assertFalse(findRecord(ACCOUNTS, id)!!.getBoolean(SyncTarget.LOCAL))
        assertEquals(3, sync.totalSize)
    }

    @Test
    fun test_givenSixtyCreates_whenSyncUp_thenBatchesOf25And25And10AndIdsRemapped() {
        for (i in 1..60) manager.createLocal(ACCOUNTS, account("local_$i"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(25, 25, 10), calls.map { it.size })
        assertTrue(calls.flatten().all { it == "POST Account" })
        assertEquals(0, queueEntries().length())
        assertEquals(60, count(ACCOUNTS))
        for (i in 1..60) assertNull(findRecord(ACCOUNTS, "local_$i"))
        assertEquals(60, (1..60).count { findRecord(ACCOUNTS, "001N$it") != null })
    }

    @Test
    fun test_givenCreateAndEntryThatReferencesIt_whenSyncUp_thenSentOneAfterTheOtherWithTheRemappedId() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.createLocal(CONTACTS, contact("local_c").put("AccountId", "local_a"))
        client.nextIds.addAll(listOf("001SA", "003SC"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(single("POST Account"), single("POST Contact")), calls)
        assertEquals("001SA", client.requests[1].requestBodyAsJson.getString("AccountId"))
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_a"))
        assertNotNull(findRecord(ACCOUNTS, "001SA"))
        assertEquals("001SA", findRecord(CONTACTS, "003SC")!!.getString("AccountId"))
    }

    @Test
    fun test_givenCreateThenUpdateOfTheSameLocalRecord_whenSyncUp_thenUpdateSentAfterTheRemap() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        manager.updateLocal(ACCOUNTS, "local_a", JSONObject().put("Phone", "1"))
        client.nextIds.add("001SA")

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(single("POST Account"), single("PATCH Account/001SA")), calls)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCreateThenUnrelatedUpdateThenCreateReferencingTheFirst_whenSyncUp_thenFirstTwoBatchedAndReferencingCreateAfter() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        update("001U", modDate = null)
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_a", "AccountId"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(listOf("POST Account", "PATCH Account/001U"), single("POST Contact")), calls)
        assertEquals("001N1", client.requests.last().requestBodyAsJson.getString("AccountId"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenParentAndChildCreatedOffline_whenSyncUp_thenParentAloneThenChildWithTheRemappedParent() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_p", "AccountId"))
        client.nextIds.addAll(listOf("001SP", "003SC"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(single("POST Account"), single("POST Contact")), calls)
        assertEquals("001SP", client.requests[1].requestBodyAsJson.getString("AccountId"))
        assertEquals("001SP", findRecord(CONTACTS, "003SC")!!.getString("AccountId"))
    }

    @Test
    fun test_givenLaterEntryIsTheRecordAnEarlierMemberPointsToInItsChanges_whenSyncUp_thenNotInTheSameBatch() {
        insertCleanRecord(ACCOUNTS, "001A", null)
        insertCleanRecord(ACCOUNTS, "001P", null)
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("ParentId", "001P"))
        manager.updateLocal(ACCOUNTS, "001P", JSONObject().put("Name", "new-001P"))
        update("001C", modDate = null)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        // The later entry waits for the outcome of the earlier one; the entries after it are batched again
        assertEquals(listOf(single("PATCH Account/001A"), listOf("PATCH Account/001P", "PATCH Account/001C")), calls)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenLaterEntryIsTheParentRefOfAnEarlierMember_whenSyncUp_thenNotInTheSameBatch() {
        insertCleanRecord(ACCOUNTS, "001P", null)
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "001P", "AccountId"))
        // Only the parentRef is left to point to the parent
        val child = queueEntries().getJSONObject(0)
        child.put(SyncQueue.CHANGES, child.getJSONObject(SyncQueue.CHANGES).apply { remove("AccountId") })
        store.update(SyncQueue.QUEUE_SOUP, child, child.getLong(SmartStore.SOUP_ENTRY_ID))
        assertEquals("001P", child.getString(SyncQueue.PARENT_REF))
        manager.updateLocal(ACCOUNTS, "001P", JSONObject().put("Name", "new-001P"))
        update("001C", modDate = null)
        client.nextIds.add("003SC")

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(single("POST Contact"), listOf("PATCH Account/001P", "PATCH Account/001C")), calls)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenLookupAndWriteBatches_whenSyncUp_thenEveryCompositeBodySetsCollateSubrequestsToFalse() {
        for (id in listOf("001A", "001B", "001C")) update(id)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(2, calls.size)
        assertTrue(calls[0].all { it.startsWith("GET ") })
        assertTrue(calls[1].all { it.startsWith("PATCH ") })
        val composites = client.requests.filter { it.path.endsWith("/composite") }
        assertEquals(2, composites.size)
        for (request in composites) {
            assertTrue(request.requestBodyAsJson.has("collateSubrequests"))
            assertEquals(false, request.requestBodyAsJson.get("collateSubrequests"))
        }
    }

    @Test
    fun test_givenWholeLookupFailsWhileFirstParticipantRewrittenAfterALeadingCreate_whenSyncUp_thenReplayRestartsAtTheBatchStartAndTheCreateGoesFirst() {
        manager.createLocal(ACCOUNTS, account("local_x"))
        for (id in listOf("001A", "001B")) update(id)
        client.nextIds.add("001SX")
        var failed = false
        envelope = {
            if (failed) {
                null
            } else {
                failed = true
                val entry = queueEntries().getJSONObject(1)
                entry.put(SyncQueue.CHANGES, JSONObject().put("Name", "changed"))
                store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
                Reply(503, "")
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget(maxAttempts = 1))

        assertEquals(SyncState.Status.DONE, sync.status)
        // The CREATE has no lookup, so the failed lookup blamed A; A was rewritten, so nobody was charged and the replay
        // restarted at the start of the batch: the CREATE is sent first, in the same request as the entries after it
        assertEquals(
            listOf(
                listOf("GET Account/001A?fields=LastModifiedDate", "GET Account/001B?fields=LastModifiedDate"),
                listOf("GET Account/001A?fields=LastModifiedDate", "GET Account/001B?fields=LastModifiedDate"),
                listOf("POST Account", "PATCH Account/001A", "PATCH Account/001B")
            ),
            calls
        )
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenEarlierLookupOutcomesAndALaterStoppingLookup_whenSyncUp_thenEarlierOutcomesArePersistedBeforeTheStop() {
        for (transportClass in listOf(true, false)) {
            tearDown()
            setUp()
            calls.clear()
            update("001A")                                    // conflict: parked
            insertCleanRecord(ACCOUNTS, "001D", LOCAL_TS)
            manager.deleteLocal(ACCOUNTS, "001D")             // gone: completes locally
            update("001C")                                    // its lookup stops the sync
            update("001E")                                    // after the stop
            sub = { method, url, _ ->
                when {
                    method != "GET" -> defaultSub(method)
                    url.contains("001A") -> Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""")
                    url.contains("001D") -> Reply(404, """[{"errorCode":"ENTITY_IS_DELETED","message":"gone"}]""")
                    url.contains("001C") ->
                        if (transportClass) Reply(503, """[{"errorCode":"SERVER_UNAVAILABLE"}]""") else Reply(400, """[{"errorCode":"INVALID_FIELD","message":"bad"}]""")
                    else -> defaultSub(method)
                }
            }

            val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

            val label = (if (transportClass) "transport-class " else "record-level ") + "$calls ${queueEntries()}"
            assertEquals(label, SyncState.Status.FAILED, sync.status)
            assertEquals(label, 1, calls.size) // lookups only: nothing was written
            val remaining = queueEntries()
            assertEquals(label, listOf("001A", "001C", "001E"), (0 until remaining.length()).map { remaining.getJSONObject(it).getString(SyncQueue.RECORD_ID) })
            // The conflict decided before the stop is persisted: parked (a park counts its attempt, as in a single replay)
            assertEquals(label, "PARKED", remaining.getJSONObject(0).getString(SyncQueue.STATUS))
            assertEquals(label, CONFLICT_ERROR, remaining.getJSONObject(0).getString(SyncQueue.LAST_ERROR))
            assertEquals(label, 1, remaining.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
            // The gone DELETE decided before the stop is completed: no entry, no record
            assertNull(label, findRecord(ACCOUNTS, "001D"))
            // The stopping entry stays pending with its attempt counted; the entry after it is untouched
            assertEquals(label, "PENDING", remaining.getJSONObject(1).getString(SyncQueue.STATUS))
            assertEquals(label, 1, remaining.getJSONObject(1).getInt(SyncQueue.ATTEMPTS))
            assertEquals(label, "PENDING", remaining.getJSONObject(2).getString(SyncQueue.STATUS))
            assertEquals(label, 0, remaining.getJSONObject(2).getInt(SyncQueue.ATTEMPTS))
        }
    }

    @Test
    fun test_givenDeleteOfLocalIdInTheSpan_whenSyncUp_thenCompletedLocallyAndBatchFlushedAroundIt() {
        update("001A", modDate = null)
        val row = JSONObject().put("Id", "local_z").put("Name", "z").put("attributes", JSONObject().put("type", "Account"))
            .put(SyncTarget.LOCAL, true).put(SyncTarget.LOCALLY_CREATED, true).put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, true)
        store.create(ACCOUNTS, row)
        seedDelete(ACCOUNTS, "local_z")
        update("001B", modDate = null)
        update("001C", modDate = null)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(single("PATCH Account/001A"), listOf("PATCH Account/001B", "PATCH Account/001C")), calls)
        assertNull(findRecord(ACCOUNTS, "local_z"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenParkedEntryInTheSpan_whenSyncUp_thenItEndsTheBatchAndTheLoopHandlesIt() {
        for (id in listOf("001A", "001B", "001C", "001D")) update(id, modDate = null)
        SyncQueue.park(store, listOf(queueEntries().getJSONObject(2).getLong(SmartStore.SOUP_ENTRY_ID)))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(listOf("PATCH Account/001A", "PATCH Account/001B"), single("PATCH Account/001D")), calls)
        assertEquals(listOf("PARKED"), statuses())
        assertEquals("001C", queueEntries().getJSONObject(0).getString(SyncQueue.RECORD_ID))
    }

    @Test
    fun test_givenUpsertBetweenUpdates_whenSyncUp_thenUpsertIsSentAloneAndFlushesTheBatch() {
        update("001A", modDate = null)
        update("001B", modDate = null)
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", "e1"))
        update("001C", modDate = null)
        update("001D", modDate = null)

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(
                listOf("PATCH Account/001A", "PATCH Account/001B"),
                single("PATCH Account/ExtId__c/e1"),
                listOf("PATCH Account/001C", "PATCH Account/001D")
            ),
            calls
        )
    }

    @Test
    fun test_givenOverwriteUpdates_whenSyncUp_thenEachIsSentAloneButDeletesAreBatched() {
        for (id in listOf("001A", "001B")) update(id, modDate = null)
        for (id in listOf("001X", "001Y")) {
            insertCleanRecord(ACCOUNTS, id, null)
            manager.deleteLocal(ACCOUNTS, id)
        }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(emptyList(), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(single("PATCH Account/001A"), single("PATCH Account/001B"), listOf("DELETE Account/001X", "DELETE Account/001Y")),
            calls
        )
    }

    // endregion

    // region Batched conflict checks

    @Test
    fun test_given30Updates_whenSyncUpLeaveIfChanged_thenEachBatchOf25And5LooksUpBeforeItWrites() {
        val ids = (1..30).map { "001%03d".format(it) }
        for (id in ids) update(id)

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        // A batch holds at most 25 entries (the clamp of maxBatchSize): its 25 lookups come before its 25 writes
        assertEquals(listOf(25, 25, 5, 5), calls.map { it.size })
        assertEquals(listOf("GET", "PATCH", "GET", "PATCH"), calls.map { it[0].substringBefore(' ') })
        assertTrue(calls.all { call -> call.all { it.substringBefore(' ') == call[0].substringBefore(' ') } })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenOneConflict_whenSyncUpLeaveIfChanged_thenItIsParkedAndTheOthersSentTogether() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001B")) Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""") else defaultSub(method)
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(
                listOf("GET Account/001A?fields=LastModifiedDate", "GET Account/001B?fields=LastModifiedDate", "GET Account/001C?fields=LastModifiedDate"),
                listOf("PATCH Account/001A", "PATCH Account/001C")
            ),
            calls
        )
        val remaining = queueEntries()
        assertEquals(1, remaining.length())
        assertEquals("PARKED", remaining.getJSONObject(0).getString(SyncQueue.STATUS))
        assertEquals(CONFLICT_ERROR, remaining.getJSONObject(0).getString(SyncQueue.LAST_ERROR))
    }

    @Test
    fun test_givenConflictOnLaterMemberAndRecordErrorOnEarlierWrite_whenSyncUpUnderStop_thenSyncStopsAndTheConflictIsParked() {
        for (id in listOf("001A", "001B")) update(id)
        sub = { method, url, _ ->
            when {
                method == "GET" && url.contains("001B") -> Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""")
                else -> defaultSub(method)
            }
        }
        // The only survivor of the lookups is written alone
        singleReply = { r ->
            if (r.method == RestRequest.RestMethod.PATCH && r.path.endsWith("001A")) Reply(400, """[{"errorCode":"INVALID_FIELD","message":"No such column"}]""") else null
        }

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

        assertEquals(SyncState.Status.FAILED, sync.status)
        val remaining = queueEntries()
        assertEquals(listOf("001A", "001B"), (0 until remaining.length()).map { remaining.getJSONObject(it).getString(SyncQueue.RECORD_ID) })
        // A follows the STOP rule: it stays pending with its attempt charged
        assertEquals("PENDING", remaining.getJSONObject(0).getString(SyncQueue.STATUS))
        assertEquals(1, remaining.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        // B's conflict decision was persisted before the writes, so it is parked although the sync stopped
        assertEquals("PARKED", remaining.getJSONObject(1).getString(SyncQueue.STATUS))
        assertEquals(CONFLICT_ERROR, remaining.getJSONObject(1).getString(SyncQueue.LAST_ERROR))
    }

    @Test
    fun test_givenOneSurvivorOfTheLookups_whenSyncUp_thenSentAloneWithoutSecondLookup() {
        for (id in listOf("001A", "001B")) update(id)
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001A")) Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""") else defaultSub(method)
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(listOf("GET Account/001A?fields=LastModifiedDate", "GET Account/001B?fields=LastModifiedDate"), single("PATCH Account/001B")),
            calls
        )
    }

    @Test
    fun test_givenWholeLookupFails_whenSyncUp_thenNothingWrittenAndOnlyFirstEntryBlamed() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        envelope = { Reply(503, """[{"errorCode":"SERVER_UNAVAILABLE"}]""") }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(1, calls.size)
        assertTrue(calls[0].all { it.startsWith("GET ") })
        assertEquals(listOf(1, 0, 0), queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getInt(SyncQueue.ATTEMPTS) } })
        assertEquals(listOf("PENDING", "PENDING", "PENDING"), statuses())
    }

    @Test
    fun test_givenBareNotFoundOnLookup_whenSyncUp_thenRecordLevelFailureNotGone() {
        for (id in listOf("001A", "001B")) update(id)
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001A")) Reply(404, """[{"errorCode":"NOT_A_RECORD","message":"bad type"}]""") else defaultSub(method)
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        val remaining = queueEntries()
        assertEquals(1, remaining.length())
        assertEquals("PARKED", remaining.getJSONObject(0).getString(SyncQueue.STATUS))
        assertFalse(remaining.getJSONObject(0).getString(SyncQueue.LAST_ERROR) == DELETED_ERROR)
        assertEquals(single("PATCH Account/001B"), calls.last())
    }

    @Test
    fun test_givenGoneOnLookup_whenDeleteAndUpdate_thenDeleteCompletesWithoutRequestAndUpdateIsParked() {
        insertCleanRecord(ACCOUNTS, "001D", LOCAL_TS)
        manager.deleteLocal(ACCOUNTS, "001D")
        update("001U")
        sub = { method, _, _ ->
            if (method == "GET") Reply(404, """[{"errorCode":"ENTITY_IS_DELETED","message":"gone"}]""") else defaultSub(method)
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, calls.size)
        assertNull(findRecord(ACCOUNTS, "001D"))
        val remaining = queueEntries()
        assertEquals(1, remaining.length())
        assertEquals(DELETED_ERROR, remaining.getJSONObject(0).getString(SyncQueue.LAST_ERROR))
    }

    // endregion

    // region Outcomes of a batch

    @Test
    fun test_givenWholeBatchFails_whenSyncUp_thenOnlyFirstEntryGetsTheAttempt() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)
        envelope = { Reply(503, "") }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(listOf(1, 0, 0), queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getInt(SyncQueue.ATTEMPTS) } })
        assertEquals(listOf("PENDING", "PENDING", "PENDING"), statuses())
    }

    @Test
    fun test_givenTransportFailuresInTheMiddle_whenSyncUp_thenAllPersistedFirstStopsAndLaterFailureUntouched() {
        for (id in listOf("001A", "001B", "001C", "001D")) update(id, modDate = null)
        sub = { method, url, _ ->
            if (url.endsWith("001B") || url.endsWith("001D")) Reply(503, """[{"errorCode":"SERVER_UNAVAILABLE"}]""") else defaultSub(method)
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        val remaining = queueEntries()
        assertEquals(2, remaining.length())
        assertEquals("001B", remaining.getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertEquals(1, remaining.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals("001D", remaining.getJSONObject(1).getString(SyncQueue.RECORD_ID))
        assertEquals(0, remaining.getJSONObject(1).getInt(SyncQueue.ATTEMPTS))
        assertFalse(findRecord(ACCOUNTS, "001C")!!.getBoolean(SyncTarget.LOCAL))
        assertFalse(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCAL))
    }

    @Test
    fun test_givenPermanentFailureInTheMiddle_whenSyncUpWithPark_thenParkedWithItsDependantAndOthersCompleted() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "001B", "AccountId"))
        sub = { method, url, _ ->
            if (url.endsWith("001B")) Reply(400, """[{"errorCode":"INVALID_FIELD","message":"No such column"}]""") else defaultSub(method)
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(listOf("PATCH Account/001A", "PATCH Account/001B", "PATCH Account/001C")), calls)
        val remaining = queueEntries()
        assertEquals(2, remaining.length())
        assertEquals("PARKED", remaining.getJSONObject(0).getString(SyncQueue.STATUS))
        assertEquals("001B", remaining.getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertEquals(1, remaining.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertTrue(remaining.getJSONObject(0).getString(SyncQueue.LAST_ERROR).contains("INVALID_FIELD"))
        // Its dependant, later in the queue, is parked by the loop
        assertEquals("PARKED", remaining.getJSONObject(1).getString(SyncQueue.STATUS))
        assertEquals("CREATE", remaining.getJSONObject(1).getString(SyncQueue.KIND))
        assertFalse(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCAL))
        assertFalse(findRecord(ACCOUNTS, "001C")!!.getBoolean(SyncTarget.LOCAL))
    }

    @Test
    fun test_givenPermanentFailureInTheMiddle_whenSyncUpWithStop_thenSuccessesAfterItPersistedLaterFailureUntouchedAndSyncFails() {
        for (id in listOf("001A", "001B", "001C", "001D", "001E")) update(id, modDate = null)
        sub = { method, url, _ ->
            when {
                url.endsWith("001B") -> Reply(400, """[{"errorCode":"INVALID_FIELD","message":"No such column"}]""")
                url.endsWith("001D") -> Reply(400, """[{"errorCode":"INVALID_FIELD","message":"Other"}]""")
                else -> defaultSub(method)
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

        assertEquals(SyncState.Status.FAILED, sync.status)
        val remaining = queueEntries()
        assertEquals(listOf("001B", "001D"), (0 until remaining.length()).map { remaining.getJSONObject(it).getString(SyncQueue.RECORD_ID) })
        assertEquals(listOf("PENDING", "PENDING"), statuses())
        assertEquals(1, remaining.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        // The failure after the stopping one is untouched
        assertEquals(0, remaining.getJSONObject(1).getInt(SyncQueue.ATTEMPTS))
        assertFalse(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCAL))
        assertFalse(findRecord(ACCOUNTS, "001C")!!.getBoolean(SyncTarget.LOCAL))
        assertFalse(findRecord(ACCOUNTS, "001E")!!.getBoolean(SyncTarget.LOCAL))
    }

    @Test
    fun test_givenNotFoundOnDeleteAndSuccessOnUpdate_whenSyncUp_thenBothComplete() {
        insertCleanRecord(ACCOUNTS, "001D", null)
        manager.deleteLocal(ACCOUNTS, "001D")
        update("001U", modDate = null)
        sub = { method, _, _ -> if (method == "DELETE") Reply(404, """[{"errorCode":"NOT_FOUND","message":"gone"}]""") else defaultSub(method) }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(listOf("PATCH Account/001U", "DELETE Account/001D")).flatten().toSet(), calls.single().toSet())
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "001D"))
    }

    @Test
    fun test_givenMissingSubResponse_whenSyncUp_thenThatEntryIsATransportFailureAndOthersPersisted() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)
        omit = "001B"

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        val remaining = queueEntries()
        assertEquals(1, remaining.length())
        assertEquals("001B", remaining.getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertEquals(1, remaining.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
    }

    // endregion

    // region In-flight batches, run state, envelope and lookup failures

    @Test
    fun test_givenDeleteLocalOfCreateInBatchInFlight_whenSyncUp_thenQueuedDeleteSentByNextSyncAndIdRemapped() {
        manager.createLocal(ACCOUNTS, account("local_x"))
        manager.createLocal(ACCOUNTS, account("local_y"))
        var done = false
        client.onRequest = {
            if (!done && it.path.endsWith("/composite")) {
                done = true
                manager.deleteLocal(ACCOUNTS, "local_x")
            }
        }

        val first = runQueueSync()

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(listOf(listOf("POST Account", "POST Account")), calls)
        val remaining = queueEntries()
        assertEquals(1, remaining.length())
        assertEquals("DELETE", remaining.getJSONObject(0).getString(SyncQueue.KIND))
        assertEquals("001N1", remaining.getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertTrue(findRecord(ACCOUNTS, "001N1")!!.getBoolean(SyncTarget.LOCALLY_DELETED))

        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(single("DELETE Account/001N1"), calls.last())
        assertNull(findRecord(ACCOUNTS, "001N1"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenUpdateFailsAndLaterCreateSucceeds_whenDeleteLocalAndSecondSyncWait_thenCreatePersistedBeforeGateReleasedAndNotResent() {
        update("001Y", modDate = null)
        manager.createLocal(ACCOUNTS, account("local_x"))
        var failed = false
        sub = { method, url, _ ->
            if (method == "PATCH" && url.endsWith("001Y") && !failed) {
                failed = true
                Reply(503, """[{"errorCode":"SERVER_UNAVAILABLE"}]""")
            } else {
                defaultSub(method)
            }
        }
        var second: Pair<SyncState, SyncUpdateCallbackQueue>? = null
        client.onRequest = {
            if (second == null && it.path.endsWith("/composite")) {
                // The create is in flight: the app deletes the record and a second sync up is waiting for the gate
                manager.deleteLocal(ACCOUNTS, "local_x")
                val sync = manager.createSyncUp(QueueSyncUpTarget() as SyncUpTarget, SyncOptions.optionsForSyncUp(emptyList(), MergeMode.LEAVE_IF_CHANGED), SyncQueue.QUEUE_SOUP, null)
                val callbacks = SyncUpdateCallbackQueue(sync.id)
                manager.runSync(sync, callbacks)
                second = sync to callbacks
            }
        }

        val first = runQueueSync()

        assertEquals(SyncState.Status.FAILED, first.status)
        val (sync, callbacks) = second!!
        val secondResult = waitTerminal(callbacks, sync.id)
        assertEquals(SyncState.Status.DONE, secondResult.status)
        // The create was sent once; the delete of its record took the queued path and went with the second sync up
        assertEquals(1, calls.flatten().count { it == "POST Account" })
        assertTrue(calls.flatten().contains("DELETE Account/001N1"))
        assertNull(findRecord(ACCOUNTS, "001N1"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenRejectedUpsertInTheRun_whenSyncUp_thenNoBatchForTheRest() {
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", "e1"))
        for (i in 1..3) manager.createLocal(CONTACTS, contact("local_c$i"))
        singleReply = { r ->
            if (r.path.contains("ExtId__c")) Reply(400, """[{"errorCode":"INVALID_FIELD","message":"bad"}]""") else null
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(calls.all { it.size == 1 && it[0].startsWith("single ") })
        assertEquals(3, calls.count { it[0] == "single POST Contact" })
        assertEquals("single PATCH Account/ExtId__c/e1", calls[0][0])
    }

    @Test
    fun test_givenMalformedEnvelope_whenSyncUp_thenFirstEntryBlamedGateReleasedAndNextSyncCompletes() {
        for (i in 1..3) manager.createLocal(ACCOUNTS, account("local_$i"))
        envelope = { Reply(200, "[1,2]") }

        val first = runQueueSync()

        assertEquals(SyncState.Status.FAILED, first.status)
        assertEquals(listOf(1, 0, 0), queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getInt(SyncQueue.ATTEMPTS) } })
        assertEquals(listOf("PENDING", "PENDING", "PENDING"), statuses())
        envelope = null

        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenServerRecordOfLaterMemberChangedByTheEarlierWrite_whenSyncUp_thenLaterMemberSentInTheSameBatchAndCompleted() {
        for (id in listOf("001A", "001B")) update(id)
        var written = false
        sub = { method, url, _ ->
            when {
                method == "PATCH" -> { written = true; defaultSub(method) }
                // B's lookup shows the old date; after A's write an automation touched B (no lookup is made then)
                method == "GET" && url.contains("001B") && written -> Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""")
                else -> defaultSub(method)
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(
                listOf("GET Account/001A?fields=LastModifiedDate", "GET Account/001B?fields=LastModifiedDate"),
                listOf("PATCH Account/001A", "PATCH Account/001B")
            ),
            calls
        )
        // B was decided by its lookup before any write: completed, not parked
        assertEquals(0, queueEntries().length())
        assertFalse(findRecord(ACCOUNTS, "001B")!!.getBoolean(SyncTarget.LOCAL))
    }

    @Test
    fun test_givenServerChangesAfterTheFirstWrite_whenSyncUp_thenLookupsSawTheServerBeforeAnyWrite() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        var written = false
        sub = { method, _, _ ->
            when {
                method == "PATCH" -> { written = true; defaultSub(method) }
                method == "GET" && written -> Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""")
                else -> defaultSub(method)
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("GET", "PATCH"), calls.map { it[0].substringBefore(' ') })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenLaterLookupFailureReachingMaxAttempts_whenSyncUp_thenThatEntryParkedOthersPendingNothingWritten() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001B")) Reply(503, """[{"errorCode":"SERVER_UNAVAILABLE"}]""") else defaultSub(method)
        }

        val sync = runQueueSync(QueueSyncUpTarget(maxAttempts = 1))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(1, calls.size)
        assertTrue(calls[0].all { it.startsWith("GET ") })
        assertEquals(listOf("PENDING", "PARKED", "PENDING"), statuses())
        assertEquals(1, queueEntries().getJSONObject(1).getInt(SyncQueue.ATTEMPTS))
    }

    // endregion

    // region Review fixes: stop, removed span, OVERWRITE recovery, rewritten entries, accepted creates

    @Test
    fun test_givenStopWhileBatchInFlight_whenSyncUp_thenResponsePersistedAndNoFurtherRequest() {
        for (id in listOf("001A", "001B", "001C", "001D")) update(id, modDate = null)
        client.onRequest = { if (it.path.endsWith("/composite")) manager.stop() }

        val sync = runQueueSync(QueueSyncUpTarget(maxBatchSize = 2))

        assertEquals(SyncState.Status.STOPPED, sync.status)
        assertEquals(listOf(listOf("PATCH Account/001A", "PATCH Account/001B")), calls)
        assertEquals(listOf("001C", "001D"), queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getString(SyncQueue.RECORD_ID) } })
        assertFalse(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCAL))
        assertFalse(findRecord(ACCOUNTS, "001B")!!.getBoolean(SyncTarget.LOCAL))
    }

    @Test
    fun test_givenRemovedEntryInTheSpan_whenSyncUp_thenSkippedAndProgressAdvancesOverTheWholeSpan() {
        for (id in listOf("001A", "001B", "001C", "001D")) update(id, modDate = null)
        QueueSyncUpTask.afterQueueRead = {
            QueueSyncUpTask.afterQueueRead = null
            store.delete(SyncQueue.QUEUE_SOUP, queueEntries().getJSONObject(1).getLong(SmartStore.SOUP_ENTRY_ID))
        }
        val syncUp = manager.createSyncUp(QueueSyncUpTarget() as SyncUpTarget, SyncOptions.optionsForSyncUp(emptyList(), MergeMode.LEAVE_IF_CHANGED), SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(syncUp.id)
        manager.runSync(syncUp, callbacks)
        val progress = mutableListOf<Int>()
        var last: SyncState
        while (true) {
            last = callbacks.getNextSyncUpdate(syncUp.id)
            progress.add(last.progress)
            if (last.status != SyncState.Status.RUNNING && last.status != SyncState.Status.NEW) break
        }

        assertEquals(SyncState.Status.DONE, last.status)
        assertEquals(listOf(listOf("PATCH Account/001A", "PATCH Account/001C", "PATCH Account/001D")), calls)
        // Nothing between the start and the end: the batch covered the whole span, the removed entry included
        assertTrue(progress.toString(), progress.none { it in 1..99 })
        assertEquals(100, last.progress)
    }

    @Test
    fun test_givenTrailingRemovedEntryAfterTwoWrites_whenSyncUp_thenProgressAdvancesOverTheWholeSpan() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)
        QueueSyncUpTask.afterQueueRead = {
            QueueSyncUpTask.afterQueueRead = null
            store.delete(SyncQueue.QUEUE_SOUP, queueEntries().getJSONObject(2).getLong(SmartStore.SOUP_ENTRY_ID))
        }
        val syncUp = manager.createSyncUp(QueueSyncUpTarget() as SyncUpTarget, SyncOptions.optionsForSyncUp(emptyList(), MergeMode.LEAVE_IF_CHANGED), SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(syncUp.id)
        manager.runSync(syncUp, callbacks)
        val progress = mutableListOf<Int>()
        var last: SyncState
        while (true) {
            last = callbacks.getNextSyncUpdate(syncUp.id)
            progress.add(last.progress)
            if (last.status != SyncState.Status.RUNNING && last.status != SyncState.Status.NEW) break
        }

        assertEquals(SyncState.Status.DONE, last.status)
        assertEquals(listOf(listOf("PATCH Account/001A", "PATCH Account/001B")), calls)
        assertTrue(progress.toString(), progress.none { it in 1..99 })
    }

    @Test
    fun test_givenLookupRejectedUnderPark_whenSyncUpLeaveIfChanged_thenThatEntryParkedAndOthersSent() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001B")) Reply(400, """[{"errorCode":"INVALID_FIELD","message":"bad"}]""") else defaultSub(method)
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/001C"), calls.last())
        assertEquals(listOf("PARKED"), statuses())
        assertTrue(queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR).contains("INVALID_FIELD"))
    }

    @Test
    fun test_givenLookupRejectedUnderStop_whenSyncUpLeaveIfChanged_thenSyncStopsBeforeAnyWrite() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001B")) Reply(400, """[{"errorCode":"INVALID_FIELD","message":"bad"}]""") else defaultSub(method)
        }

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(1, calls.size)
        assertTrue(calls[0].all { it.startsWith("GET ") })
        assertEquals(listOf("PENDING", "PENDING", "PENDING"), statuses())
        assertEquals(listOf(0, 1, 0), queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getInt(SyncQueue.ATTEMPTS) } })
    }

    @Test
    fun test_givenMemberRemovedDuringTheLookups_whenSyncUpLeaveIfChanged_thenDroppedAndOthersSent() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        var removed = false
        client.onRequest = {
            if (!removed && it.path.endsWith("/composite")) {
                removed = true
                store.delete(SyncQueue.QUEUE_SOUP, queueEntries().getJSONObject(1).getLong(SmartStore.SOUP_ENTRY_ID))
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/001C"), calls.last())
        assertEquals(2, calls.size)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenWholeWriteFailureReachingMaxAttempts_whenSyncUp_thenFirstEntryParkedAndOthersPending() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)
        envelope = { Reply(503, "") }

        val sync = runQueueSync(QueueSyncUpTarget(maxAttempts = 1))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(listOf("PARKED", "PENDING", "PENDING"), statuses())
        assertEquals(listOf(1, 0, 0), queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it).getInt(SyncQueue.ATTEMPTS) } })
    }

    @Test
    fun test_givenRecognizedNotFoundOnUpdateWrite_whenSyncUpLeaveIfChangedUnderParkOrStop_thenForceParkedWithTheServerError() {
        for (policy in listOf(PermanentErrorPolicy.PARK, PermanentErrorPolicy.STOP)) {
            tearDown()
            setUp()
            for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)
            sub = { method, url, _ ->
                if (url.endsWith("001B")) Reply(404, """[{"errorCode":"NOT_FOUND","message":"gone"}]""") else defaultSub(method)
            }

            val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = policy))

            assertEquals(policy.name, SyncState.Status.DONE, sync.status)
            assertEquals(listOf("PARKED"), statuses())
            assertTrue(queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR).contains("NOT_FOUND"))
            assertFalse(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCAL))
            assertFalse(findRecord(ACCOUNTS, "001C")!!.getBoolean(SyncTarget.LOCAL))
        }
    }

    @Test
    fun test_givenBareNotFoundOnUpdateWrite_whenSyncUpUnderStop_thenFollowsThePolicyAndStops() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)
        sub = { method, url, _ -> if (url.endsWith("001B")) Reply(404, "") else defaultSub(method) }

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(listOf("PENDING"), statuses())
        assertEquals("001B", queueEntries().getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertEquals(1, queueEntries().getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
    }

    @Test
    fun test_givenMemberRewrittenDuringTheLookupsWithAConflictAnswer_whenSyncUp_thenNoOutcomeAppliedAndBatchRebuilt() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        var lookups = 0
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001B")) {
                lookups++
                Reply(200, """{"LastModifiedDate":"${if (lookups == 1) NEWER_TS else OLDER_TS}"}""")
            } else {
                defaultSub(method)
            }
        }
        var rewritten = false
        client.onRequest = {
            if (!rewritten && it.path.endsWith("/composite")) {
                rewritten = true
                val entry = queueEntries().getJSONObject(1)
                entry.put(SyncQueue.CHANGES, JSONObject().put("Name", "changed"))
                store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(2, lookups)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/001B", "PATCH Account/001C"), calls.last())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenWholeLookupFailsWhileFirstParticipantRewrittenOrRemoved_whenSyncUp_thenNoAttemptChargedNothingParkedAndReplayRestartsAtTheEntry() {
        for (removeIt in listOf(false, true)) {
            tearDown()
            setUp()
            calls.clear()
            for (id in listOf("001A", "001B", "001C")) update(id)
            var failed = false
            envelope = {
                if (failed) {
                    null
                } else {
                    failed = true
                    val entry = queueEntries().getJSONObject(0)
                    if (removeIt) {
                        store.delete(SyncQueue.QUEUE_SOUP, entry.getLong(SmartStore.SOUP_ENTRY_ID))
                    } else {
                        entry.put(SyncQueue.CHANGES, JSONObject().put("Name", "changed"))
                        store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
                    }
                    Reply(503, "")
                }
            }

            val sync = runQueueSync(QueueSyncUpTarget(maxAttempts = 1))

            // The failed lookup blamed nobody (maxAttempts = 1 would have parked the entry): the replay restarted and went on
            assertEquals("removed=$removeIt", SyncState.Status.DONE, sync.status)
            val first = listOf("GET Account/001A?fields=LastModifiedDate", "GET Account/001B?fields=LastModifiedDate", "GET Account/001C?fields=LastModifiedDate")
            val ids = if (removeIt) listOf("001B", "001C") else listOf("001A", "001B", "001C")
            assertEquals(
                listOf(first, ids.map { "GET Account/$it?fields=LastModifiedDate" }, ids.map { "PATCH Account/$it" }),
                calls
            )
            assertEquals(0, queueEntries().length())
        }
    }

    @Test
    fun test_givenLeadingCreateThenUpdates_whenWholeLookupFails_thenOnlyTheFirstLookupParticipantIsCharged() {
        manager.createLocal(ACCOUNTS, account("local_x"))
        for (id in listOf("001A", "001B")) update(id)
        envelope = { subs -> if (subs.getJSONObject(0).getString("method") == "GET") Reply(503, "") else null }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        assertEquals(1, calls.size)
        assertTrue(calls[0].all { it.startsWith("GET ") })
        val remaining = queueEntries()
        assertEquals(listOf("CREATE", "UPDATE", "UPDATE"), (0 until 3).map { remaining.getJSONObject(it).getString(SyncQueue.KIND) })
        assertEquals(listOf(0, 1, 0), (0 until 3).map { remaining.getJSONObject(it).getInt(SyncQueue.ATTEMPTS) })
    }

    @Test
    fun test_givenCreateOutcomePersistedDuringTheDrain_whenLaterMemberIsPersisted_thenTheCreateIsNoLongerInFlight() {
        manager.createLocal(ACCOUNTS, account("local_x"))
        manager.createLocal(ACCOUNTS, account("local_z"))
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_z", "AccountId"))
        var inFlightDuringDrain: Boolean? = null
        // Reached while the outcome of the second create is persisted: the first one is already persisted
        QueueSyncUpTask.beforeRowRemapWrite = { _, _ ->
            QueueSyncUpTask.beforeRowRemapWrite = null
            inFlightDuringDrain = SyncQueue.isInFlight(store, ACCOUNTS, "local_x")
        }

        val sync = runQueueSync()

        QueueSyncUpTask.beforeRowRemapWrite = null
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "POST Account"), calls[0])
        // Freed as soon as the outcome was persisted, not at the end of the batch
        assertEquals(false, inFlightDuringDrain)
    }

    @Test
    fun test_givenPersistingTheOutcomeOfACreateFails_whenSyncUp_thenLaterOutcomesPersistedSyncFailsAndNextRunSendsTheCreateAgain() {
        manager.createLocal(ACCOUNTS, account("local_x"))
        update("001A", modDate = null)
        update("001B", modDate = null)
        // A row that refers to the create: remapping it is part of persisting the create's outcome
        manager.createLocal(CONTACTS, contact("local_c"), LocalParent(ACCOUNTS, "local_x", "AccountId"))
        client.nextIds.addAll(listOf("001SX", "003SC"))
        QueueSyncUpTask.beforeRowRemapWrite = { _, _ ->
            QueueSyncUpTask.beforeRowRemapWrite = null
            throw IllegalStateException("injected store failure")
        }

        val first = runQueueSync()

        QueueSyncUpTask.beforeRowRemapWrite = null
        assertEquals(SyncState.Status.FAILED, first.status)
        assertEquals(listOf(listOf("POST Account", "PATCH Account/001A", "PATCH Account/001B")), calls)
        // The outcomes after the failing one were persisted; the create is as it was: pending, no attempt, no marker
        val remaining = queueEntries()
        assertEquals(listOf("local_x", "local_c"), (0 until remaining.length()).map { remaining.getJSONObject(it).getString(SyncQueue.RECORD_ID) })
        val create = remaining.getJSONObject(0)
        assertEquals("PENDING", create.getString(SyncQueue.STATUS))
        assertEquals(0, create.optInt(SyncQueue.ATTEMPTS, 0))
        assertFalse(create.optBoolean(SyncQueue.ACCEPTED_UNRESOLVED, false))
        assertFalse(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCAL))
        assertFalse(findRecord(ACCOUNTS, "001B")!!.getBoolean(SyncTarget.LOCAL))
        assertFalse(SyncQueue.isInFlight(store, ACCOUNTS, "local_x"))

        // The replay gate was released: the next run goes through and sends the create again
        calls.clear()
        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf("POST Account", "POST Contact"), calls.flatten().filter { it.startsWith("POST") || it.startsWith("single POST") }.map { it.removePrefix("single ") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCompositeAnswersInReverseOrder_whenSyncUpOfCreates_thenEachRecordIsRemappedToItsOwnServerId() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        manager.createLocal(ACCOUNTS, account("local_2"))
        manager.updateLocal(ACCOUNTS, "local_1", JSONObject().put("Phone", "1"))
        manager.updateLocal(ACCOUNTS, "local_2", JSONObject().put("Phone", "2"))
        envelope = { subs ->
            if (subs.length() == 2 && subs.getJSONObject(0).getString("method") == "POST") {
                val out = JSONArray()
                for (k in subs.length() - 1 downTo 0) {
                    out.put(
                        JSONObject().put("body", JSONObject().put("id", "001S${k + 1}").put("success", true)).put("httpHeaders", JSONObject())
                            .put("httpStatusCode", 201).put("referenceId", subs.getJSONObject(k).getString("referenceId"))
                    )
                }
                Reply(200, JSONObject().put("compositeResponse", out).toString())
            } else {
                null
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("POST Account", "POST Account"), calls[0])
        assertNull(findRecord(ACCOUNTS, "local_1"))
        assertNull(findRecord(ACCOUNTS, "local_2"))
        // Entry order, not answer order: the first create got 001S1, the second 001S2
        assertEquals("1", findRecord(ACCOUNTS, "001S1")!!.getString("Phone"))
        assertEquals("2", findRecord(ACCOUNTS, "001S2")!!.getString("Phone"))
        assertEquals(listOf("PATCH Account/001S1", "PATCH Account/001S2"), calls.drop(1).flatten().map { it.removePrefix("single ") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenSubResponseWithoutReferenceId_whenSyncUpOfCreates_thenNothingIsMappedByPositionAndFirstEntryBlamed() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        manager.createLocal(ACCOUNTS, account("local_2"))
        envelope = { subs ->
            val out = JSONArray()
            for (k in 0 until subs.length()) {
                val one = JSONObject().put("body", JSONObject().put("id", "001S${k + 1}").put("success", true)).put("httpHeaders", JSONObject()).put("httpStatusCode", 201)
                if (k == 0) one.put("referenceId", subs.getJSONObject(k).getString("referenceId"))
                out.put(one)
            }
            Reply(200, JSONObject().put("compositeResponse", out).toString())
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        // Not understood: no id was taken by position, the records are as they were; the first entry is blamed as for any bad envelope
        assertNotNull(findRecord(ACCOUNTS, "local_1"))
        assertNotNull(findRecord(ACCOUNTS, "local_2"))
        assertNull(findRecord(ACCOUNTS, "001S1"))
        assertNull(findRecord(ACCOUNTS, "001S2"))
        val remaining = queueEntries()
        assertEquals(listOf(1, 0), (0 until 2).map { remaining.getJSONObject(it).getInt(SyncQueue.ATTEMPTS) })
    }

    @Test
    fun test_givenGoneDeleteAndUpdateWhoseWriteFailsUnderStop_whenSyncUpLeaveIfChanged_thenDeleteCompletedBeforeTheWritesAndSyncFails() {
        update("001A")
        insertCleanRecord(ACCOUNTS, "001D", LOCAL_TS)
        manager.deleteLocal(ACCOUNTS, "001D")
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001D")) Reply(404, """[{"errorCode":"ENTITY_IS_DELETED","message":"gone"}]""") else defaultSub(method)
        }
        singleReply = { r ->
            if (r.method == RestRequest.RestMethod.PATCH) Reply(400, """[{"errorCode":"INVALID_FIELD","message":"No such column"}]""") else null
        }

        val sync = runQueueSync(QueueSyncUpTarget(onPermanentError = PermanentErrorPolicy.STOP))

        assertEquals(SyncState.Status.FAILED, sync.status)
        // The DELETE was decided by its lookup: completed locally before the write of A
        assertNull(findRecord(ACCOUNTS, "001D"))
        val remaining = queueEntries()
        assertEquals(listOf("001A"), (0 until remaining.length()).map { remaining.getJSONObject(it).getString(SyncQueue.RECORD_ID) })
        assertEquals("PENDING", remaining.getJSONObject(0).getString(SyncQueue.STATUS))
        assertEquals(1, remaining.getJSONObject(0).getInt(SyncQueue.ATTEMPTS))
        assertEquals(listOf("GET Account/001A?fields=LastModifiedDate", "GET Account/001D?fields=LastModifiedDate"), calls[0])
    }

    @Test
    fun test_givenEarlierStopAndMarkerWriteOfALaterAcceptedCreateFails_whenSyncUp_thenSyncFailsAndNextRunSendsTheCreateAgain() {
        update("001Y", modDate = null)
        manager.createLocal(ACCOUNTS, account("local_x"))
        sub = { method, _, _ ->
            when (method) {
                "PATCH" -> Reply(503, """[{"errorCode":"SERVER_UNAVAILABLE"}]""")
                "POST" -> Reply(201, "{}")
                else -> defaultSub(method)
            }
        }
        QueueSyncUpTask.beforeAcceptanceWrite = {
            QueueSyncUpTask.beforeAcceptanceWrite = null
            throw IllegalStateException("injected store failure")
        }

        val first = runQueueSync()

        QueueSyncUpTask.beforeAcceptanceWrite = null
        assertEquals(SyncState.Status.FAILED, first.status)
        val create = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }.single { it.getString(SyncQueue.KIND) == "CREATE" }
        // The acceptance could not be remembered: nothing tells the next run that the server may have the record
        assertFalse(create.optBoolean(SyncQueue.ACCEPTED_UNRESOLVED, false))
        assertEquals("PENDING", create.getString(SyncQueue.STATUS))
        assertFalse(SyncQueue.isInFlight(store, ACCOUNTS, "local_x"))

        sub = { method, _, _ -> defaultSub(method) }
        calls.clear()
        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertTrue(calls.flatten().any { it.removePrefix("single ") == "POST Account" })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenMarkerWriteOfAnAcceptedCreateFails_whenSyncUp_thenLaterSuccessesPersistedSyncFailsAndNextRunSendsTheCreateAgain() {
        manager.createLocal(ACCOUNTS, account("local_x"))
        update("001A", modDate = null)
        update("001B", modDate = null)
        sub = { method, _, _ -> if (method == "POST") Reply(201, "{}") else defaultSub(method) }
        QueueSyncUpTask.beforeAcceptanceWrite = {
            QueueSyncUpTask.beforeAcceptanceWrite = null
            throw IllegalStateException("injected store failure")
        }

        val first = runQueueSync()

        QueueSyncUpTask.beforeAcceptanceWrite = null
        assertEquals(SyncState.Status.FAILED, first.status)
        assertEquals(listOf(listOf("POST Account", "PATCH Account/001A", "PATCH Account/001B")), calls)
        // The later successes were persisted; the create is as it was, with no durable marker
        val remaining = queueEntries()
        assertEquals(1, remaining.length())
        assertEquals("CREATE", remaining.getJSONObject(0).getString(SyncQueue.KIND))
        assertEquals("PENDING", remaining.getJSONObject(0).getString(SyncQueue.STATUS))
        assertFalse(remaining.getJSONObject(0).optBoolean(SyncQueue.ACCEPTED_UNRESOLVED, false))
        assertFalse(SyncQueue.isInFlight(store, ACCOUNTS, "local_x"))

        sub = { method, _, _ -> defaultSub(method) }
        calls.clear()
        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(listOf(single("POST Account")), calls)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenEntryRewrittenBetweenRevalidationAndSaveOfAConflictPark_whenSyncUp_thenNothingParkedAndReplayRestartsAtTheBatchStart() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        var lookups = 0
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001B")) {
                lookups++
                Reply(200, """{"LastModifiedDate":"${if (lookups == 1) NEWER_TS else OLDER_TS}"}""")
            } else {
                defaultSub(method)
            }
        }
        var turns = 0
        QueueSyncUpTask.beforeLookupOutcomeWrite = {
            // Fires before each outcome, in queue order: rewrite B just before its outcome is saved
            if (++turns == 2) {
                val entry = queueEntries().getJSONObject(1)
                entry.put(SyncQueue.CHANGES, JSONObject().put("Name", "changed"))
                store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        // B's conflict answer was not applied to the rewritten entry: asked again (older now), so all three were sent
        assertEquals(2, lookups)
        assertEquals(listOf("PATCH Account/001A", "PATCH Account/001B", "PATCH Account/001C"), calls.last())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenDeleteRewrittenToAnotherRecordBetweenRevalidationAndSave_whenSyncUp_thenGoneResultDoesNotConsumeItAndReplayRestarts() {
        insertCleanRecord(ACCOUNTS, "001D", LOCAL_TS)
        insertCleanRecord(ACCOUNTS, "001E", LOCAL_TS)
        manager.deleteLocal(ACCOUNTS, "001D")
        update("001B")
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001D")) Reply(404, """[{"errorCode":"ENTITY_IS_DELETED","message":"gone"}]""") else defaultSub(method)
        }
        QueueSyncUpTask.beforeLookupOutcomeWrite = {
            QueueSyncUpTask.beforeLookupOutcomeWrite = null
            val entry = queueEntries().getJSONObject(0)
            assertEquals("001D", entry.getString(SyncQueue.RECORD_ID))
            entry.put(SyncQueue.RECORD_ID, "001E")
            store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        // The gone answer of D was not applied to the entry, now the delete of E: D's row was not completed by it
        assertNotNull(findRecord(ACCOUNTS, "001D"))
        assertEquals(1, calls.flatten().count { it.contains("GET Account/001D") })
        assertEquals(1, calls.flatten().count { it.contains("DELETE Account/001E") })
    }

    @Test
    fun test_givenEntryRemovedBetweenRevalidationAndSaveOfAConflictPark_whenSyncUp_thenNothingWrittenAndNoRestart() {
        for (id in listOf("001A", "001B")) update(id)
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001A")) Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""") else defaultSub(method)
        }
        QueueSyncUpTask.beforeLookupOutcomeWrite = {
            QueueSyncUpTask.beforeLookupOutcomeWrite = null
            store.delete(SyncQueue.QUEUE_SOUP, queueEntries().getJSONObject(0).getLong(SmartStore.SOUP_ENTRY_ID))
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        // Removed: its outcome is dropped (not parked), the others are sent without a second lookup round
        assertEquals(listOf(single("PATCH Account/001B")), calls.takeLast(1))
        assertEquals(1, calls.count { it[0].startsWith("GET") })
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenAcceptedCreateWithSavedMarkerAfterStop_whenNextRunInABatch_thenItIsSentAgainAndTheMarkerGoesWithTheEntry() {
        update("001Y", modDate = null)
        manager.createLocal(ACCOUNTS, account("local_x"))
        sub = { method, _, _ ->
            when (method) {
                "PATCH" -> Reply(503, """[{"errorCode":"SERVER_UNAVAILABLE"}]""")
                "POST" -> Reply(201, "{}")
                else -> defaultSub(method)
            }
        }
        assertEquals(SyncState.Status.FAILED, runQueueSync().status)
        val create = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }.single { it.getString(SyncQueue.KIND) == "CREATE" }
        assertTrue(create.optBoolean(SyncQueue.ACCEPTED_UNRESOLVED))
        assertEquals("PENDING", create.getString(SyncQueue.STATUS))

        // Next run: the marker does not hold the entry back, it is sent again (here with another write, in one batch)
        update("001Z", modDate = null)
        sub = { method, _, _ -> defaultSub(method) }
        calls.clear()
        val second = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertTrue(calls.flatten().count { it == "POST Account" } == 1)
        assertTrue(calls.any { call -> call.contains("POST Account") && call.size > 1 })
        assertEquals(0, queueEntries().length())
        assertNull(findRecord(ACCOUNTS, "local_x"))
        assertNotNull(findRecord(ACCOUNTS, "001N1"))
    }

    @Test
    fun test_givenAbandonedBatchAfterStaleOutcome_whenLaterUpsertRejectedUnderPark_thenEditOfItsDestinationStillWaitsBehindIt() {
        update("001A")
        update("001B")
        manager.createLocal(ACCOUNTS, account("local_u").put("ExtId__c", "X"))
        insertCleanRecord(ACCOUNTS, "001W", LOCAL_TS)
        manager.updateLocal(ACCOUNTS, "001W", JSONObject().put("Name", "newer"))
        var lookupsOfB = 0
        sub = { method, url, _ ->
            when {
                method == "GET" && url.contains("001A") -> Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""")
                // B conflicts the first time only: its outcome is saved stale, the rewritten entry is checked again
                method == "GET" && url.contains("001B") -> Reply(200, """{"LastModifiedDate":"${if (++lookupsOfB == 1) NEWER_TS else OLDER_TS}"}""")
                else -> defaultSub(method)
            }
        }
        singleReply = { r ->
            when {
                r.method == RestRequest.RestMethod.GET && r.path.contains("ExtId__c") -> Reply(200, """{"Id":"001W"}""")
                r.path.contains("ExtId__c") -> Reply(400, """[{"errorCode":"INVALID_FIELD","message":"bad"}]""")
                r.method == RestRequest.RestMethod.GET -> Reply(200, """{"LastModifiedDate":"$OLDER_TS"}""")
                else -> null
            }
        }
        var turns = 0
        QueueSyncUpTask.beforeLookupOutcomeWrite = {
            // A's conflict is parked (turn 1); B is rewritten before its outcome is saved (turn 2): the batch is abandoned
            if (++turns == 2) {
                val entry = queueEntries().getJSONObject(1)
                entry.put(SyncQueue.CHANGES, JSONObject().put("Name", "changed"))
                store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
            }
        }

        val sync = runQueueSync(QueueSyncUpTarget("ExtId__c"))

        assertEquals(SyncState.Status.DONE, sync.status)
        // The stale flag of the abandoned batch must not leak into the park of the upsert: its destination stays blocked
        assertEquals(0, client.requests.count { it.path.endsWith("001W") })
        assertTrue(queueEntries().let { q -> (0 until q.length()).any { q.getJSONObject(it).getString(SyncQueue.RECORD_ID) == "001W" } })
    }

    @Test
    fun test_givenUpdateOfALocalIdRecord_whenSyncUp_thenItIsNotBatched() {
        update("001A", modDate = null)
        insertCleanRecord(ACCOUNTS, "local_u", null)
        manager.updateLocal(ACCOUNTS, "local_u", JSONObject().put("Name", "new"))
        update("001B", modDate = null)

        runQueueSync()

        assertEquals(single("PATCH Account/001A"), calls.first())
        assertTrue(calls.none { it.size > 1 && it.any { line -> line.contains("local_u") } })
    }

    @Test
    fun test_givenLookupsAndWrites_whenSyncUp_thenReferenceIdsStartWithALetterAndAreDistinctPerRequest() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        manager.createLocal(ACCOUNTS, account("local_x"))

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(2, referenceIds.size)
        for (ids in referenceIds) {
            assertTrue(ids.toString(), ids.all { it.first().isLetter() })
            assertEquals(ids.toString(), ids.size, ids.toSet().size)
        }
    }

    @Test
    fun test_givenOverwriteUpdateOfRecordDeletedOnServer_whenSyncUp_thenSentAloneWithRecoveryAndDeletesBatchAroundIt() {
        for (id in listOf("001D1", "001D2", "001D3", "001D4")) insertCleanRecord(ACCOUNTS, id, null)
        manager.deleteLocal(ACCOUNTS, "001D1")
        manager.deleteLocal(ACCOUNTS, "001D2")
        update("001Z", modDate = null)
        manager.deleteLocal(ACCOUNTS, "001D3")
        manager.deleteLocal(ACCOUNTS, "001D4")
        client.nextIds.add("001NEW")
        singleReply = { r ->
            if (r.method == RestRequest.RestMethod.PATCH && r.path.endsWith("001Z")) Reply(404, """[{"errorCode":"NOT_FOUND","message":"gone"}]""") else null
        }

        val sync = runQueueSync(options = SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE))

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(
                listOf("DELETE Account/001D1", "DELETE Account/001D2"),
                single("PATCH Account/001Z"),
                single("POST Account"),
                listOf("DELETE Account/001D3", "DELETE Account/001D4")
            ),
            calls
        )
        assertNotNull(findRecord(ACCOUNTS, "001NEW"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenMemberRewrittenDuringTheLookups_whenSyncUpLeaveIfChanged_thenBatchAbandonedAndDecisionsDiscarded() {
        for (id in listOf("001A", "001B", "001C")) update(id)
        var lookups = 0
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001B")) {
                lookups++
                // The first answer says unchanged; had it been kept, the second one (a conflict) would never be asked for
                Reply(200, """{"LastModifiedDate":"${if (lookups == 1) OLDER_TS else NEWER_TS}"}""")
            } else {
                defaultSub(method)
            }
        }
        var rewritten = false
        client.onRequest = {
            if (!rewritten && it.path.endsWith("/composite")) {
                rewritten = true
                val entry = queueEntries().getJSONObject(1)
                entry.put(SyncQueue.CHANGES, JSONObject().put("Name", "changed"))
                store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(2, lookups)
        val lookupCall = listOf("GET Account/001A?fields=LastModifiedDate", "GET Account/001B?fields=LastModifiedDate", "GET Account/001C?fields=LastModifiedDate")
        assertEquals(listOf(lookupCall, lookupCall, listOf("PATCH Account/001A", "PATCH Account/001C")), calls)
        assertEquals(listOf("PARKED"), statuses())
        assertEquals(CONFLICT_ERROR, queueEntries().getJSONObject(0).getString(SyncQueue.LAST_ERROR))
    }

    @Test
    fun test_givenSoleSurvivorRewrittenDuringTheLookups_whenSyncUpLeaveIfChanged_thenItsConflictCheckRunsAgain() {
        for (id in listOf("001A", "001B")) update(id)
        sub = { method, url, _ ->
            if (method == "GET" && url.contains("001A")) Reply(200, """{"LastModifiedDate":"$NEWER_TS"}""") else defaultSub(method)
        }
        singleReply = { r -> if (r.method == RestRequest.RestMethod.GET) Reply(200, """{"LastModifiedDate":"$OLDER_TS"}""") else null }
        var rewritten = false
        client.onRequest = {
            if (!rewritten && it.path.endsWith("/composite")) {
                rewritten = true
                val entry = queueEntries().getJSONObject(1)
                entry.put(SyncQueue.CHANGES, JSONObject().put("Name", "changed"))
                store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(
            listOf(
                listOf("GET Account/001A?fields=LastModifiedDate", "GET Account/001B?fields=LastModifiedDate"),
                single("GET Account/001B?fields=LastModifiedDate"),
                single("PATCH Account/001B")
            ),
            calls
        )
        assertEquals("changed", client.requests.last().requestBodyAsJson.getString("Name"))
        assertEquals(listOf("PARKED"), statuses())
    }

    @Test
    fun test_givenEarlierStopAndLaterCreateAcceptedWithoutUsableId_whenSyncUp_thenAcceptanceIsPersistedAndDeleteLocalDoesNotRemoveIt() {
        update("001Y", modDate = null)
        manager.createLocal(ACCOUNTS, account("local_x"))
        sub = { method, _, _ ->
            when (method) {
                "PATCH" -> Reply(503, """[{"errorCode":"SERVER_UNAVAILABLE"}]""")
                "POST" -> Reply(201, "{}")
                else -> defaultSub(method)
            }
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.FAILED, sync.status)
        val create = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }.single { it.getString(SyncQueue.KIND) == "CREATE" }
        assertTrue(create.optBoolean(SyncQueue.ACCEPTED_UNRESOLVED))
        assertEquals(0, create.getInt(SyncQueue.ATTEMPTS))
        // The record may exist on the server: the app's delete is queued, the local record is not removed
        manager.deleteLocal(ACCOUNTS, "local_x")
        assertTrue(findRecord(ACCOUNTS, "local_x")!!.getBoolean(SyncTarget.LOCALLY_DELETED))
    }

    // endregion

    // region Dispatch boundary

    @Test
    fun test_givenMemberRemovedAfterBuild_whenSyncUp_thenDroppedAndOthersSent() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)
        QueueSyncUpTask.afterBatchBuilt = {
            QueueSyncUpTask.afterBatchBuilt = null
            val entry = queueEntries().getJSONObject(1)
            store.delete(SyncQueue.QUEUE_SOUP, entry.getLong(SmartStore.SOUP_ENTRY_ID))
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(listOf("PATCH Account/001A", "PATCH Account/001C")), calls)
    }

    @Test
    fun test_givenMemberChangedAfterBuild_whenSyncUp_thenBatchAbandonedAndRebuiltWithTheNewChanges() {
        for (id in listOf("001A", "001B", "001C")) update(id, modDate = null)
        QueueSyncUpTask.afterBatchBuilt = {
            QueueSyncUpTask.afterBatchBuilt = null
            val entry = queueEntries().getJSONObject(1)
            entry.put(SyncQueue.CHANGES, JSONObject().put("Name", "changed"))
            store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
        }
        var bodies = emptyList<String>()
        sub = { method, _, body ->
            body?.optString("Name")?.takeIf { it.isNotEmpty() }?.let { bodies = bodies + it }
            defaultSub(method)
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(1, calls.size)
        assertEquals(3, calls[0].size)
        assertTrue(bodies.contains("changed"))
        assertEquals(0, queueEntries().length())
    }

    // endregion

    // region Helpers

    /** A target that overrides `updateOnServer`: batched entries would bypass it, so it keeps `maxBatchSize` at 1 */
    class OverridingTarget(json: JSONObject) : QueueSyncUpTarget(json) {
        override fun updateOnServer(syncManager: SyncManager, objectType: String, objectId: String, fields: Map<String, Any>): Int {
            updates.add(objectId)
            return super.updateOnServer(syncManager, objectType, objectId, fields)
        }

        override fun asJSON(): JSONObject = super.asJSON().put("maxBatchSize", 1)

        companion object {
            val updates = mutableListOf<String>()
        }
    }

    private var omit: String? = null
    private val referenceIds = mutableListOf<List<String>>()

    private fun defaultSub(method: String): Reply = when (method) {
        "POST" -> Reply(201, """{"id":"001N${++createCounter}","success":true}""")
        "GET" -> Reply(200, """{"LastModifiedDate":"$OLDER_TS"}""")
        else -> Reply(204, "")
    }

    private var singleReply: ((RestRequest) -> Reply?)? = null

    private fun single(line: String) = listOf("single $line")

    private fun tail(method: String, url: String) = "$method ${url.substringAfter("/sobjects/")}"

    private fun answer(request: RestRequest): Reply? {
        if (!request.path.endsWith("/composite")) {
            calls.add(listOf("single ${request.method} ${request.path.substringAfter("/sobjects/")}"))
            return singleReply?.invoke(request)
        }
        val subs = request.requestBodyAsJson.getJSONArray("compositeRequest")
        referenceIds.add((0 until subs.length()).map { subs.getJSONObject(it).getString("referenceId") })
        calls.add((0 until subs.length()).map { k -> subs.getJSONObject(k).let { tail(it.getString("method"), it.getString("url")) } })
        envelope?.invoke(subs)?.let { return it }
        val out = JSONArray()
        for (k in 0 until subs.length()) {
            val s = subs.getJSONObject(k)
            if (omit?.let { s.getString("url").endsWith(it) } == true) continue
            val r = sub(s.getString("method"), s.getString("url"), s.optJSONObject("body"))
            val body = if (r.body.isEmpty()) JSONObject.NULL else JSONTokener(r.body).nextValue()
            out.put(JSONObject().put("body", body).put("httpHeaders", JSONObject()).put("httpStatusCode", r.status).put("referenceId", s.getString("referenceId")))
        }
        return Reply(200, JSONObject().put("compositeResponse", out).toString())
    }

    /** An UPDATE entry of a clean record of the given local modification date */
    private fun update(id: String, modDate: String? = LOCAL_TS) {
        insertCleanRecord(ACCOUNTS, id, modDate)
        manager.updateLocal(ACCOUNTS, id, JSONObject().put("Name", "new-$id"))
    }

    private fun waitTerminal(callbacks: SyncUpdateCallbackQueue, id: Long): SyncState {
        while (true) {
            val state = callbacks.getNextSyncUpdate(id)
            if (state.status != SyncState.Status.RUNNING && state.status != SyncState.Status.NEW) return state
        }
    }

    /** Queues a DELETE of an unsent record (deleteLocal itself removes such a record): the row is flagged and a DELETE entry follows */
    private fun seedDelete(soupName: String, id: String) {
        val row = findRecord(soupName, id)!!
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

    private fun findRecord(soupName: String, id: String): JSONObject? =
        store.query(QuerySpec.buildExactQuerySpec(soupName, "Id", id, null, null, 10), 0).optJSONObject(0)

    private fun count(soupName: String) = store.countQuery(QuerySpec.buildAllQuerySpec(soupName, null, null, 100))

    private fun queueEntries(): JSONArray = store.query(
        QuerySpec.buildAllQuerySpec(SyncQueue.QUEUE_SOUP, SyncQueue.SEQUENCE, QuerySpec.Order.ascending, 100),
        0
    )

    private fun insertCleanRecord(soup: String, id: String, modDate: String?) {
        val record = JSONObject()
            .put("Id", id)
            .put("Name", "name-$id")
            .put("attributes", JSONObject().put("type", "Account"))
            .put(SyncTarget.LOCAL, false)
            .put(SyncTarget.LOCALLY_CREATED, false)
            .put(SyncTarget.LOCALLY_UPDATED, false)
            .put(SyncTarget.LOCALLY_DELETED, false)
        modDate?.let { record.put("LastModifiedDate", it) }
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
        private const val DB_NAME = "queueBatchedReplayTestDb"
        private const val ACCOUNTS = "accounts"
        private const val CONTACTS = "contacts"
        private const val OLDER_TS = "2024-01-01T10:00:00.000+0000"
        private const val LOCAL_TS = "2024-01-02T10:00:00.000+0000"
        private const val NEWER_TS = "2024-01-03T10:00:00.000+0000"
        private const val CONFLICT_ERROR = "Server record changed since the last sync down"
        private const val DELETED_ERROR = "Server record was deleted"
    }

    // endregion
}
