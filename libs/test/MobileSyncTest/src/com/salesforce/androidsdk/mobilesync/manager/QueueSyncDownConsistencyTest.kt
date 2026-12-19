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
import com.salesforce.androidsdk.mobilesync.target.BriefcaseSyncDownTarget
import com.salesforce.androidsdk.mobilesync.target.ParentChildrenSyncDownTarget
import com.salesforce.androidsdk.mobilesync.target.ParentChildrenSyncTargetHelper
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget
import com.salesforce.androidsdk.mobilesync.target.SoqlSyncDownTarget
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.target.SyncDownTarget
import com.salesforce.androidsdk.mobilesync.util.BriefcaseObjectInfo
import com.salesforce.androidsdk.mobilesync.util.ChildrenInfo
import com.salesforce.androidsdk.mobilesync.util.ParentInfo
import com.salesforce.androidsdk.mobilesync.util.SyncOptions
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.mobilesync.util.SyncState.MergeMode
import com.salesforce.androidsdk.mobilesync.util.SyncUpdateCallbackQueue
import com.salesforce.androidsdk.smartstore.store.IndexSpec
import com.salesforce.androidsdk.smartstore.store.QuerySpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertNotEquals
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
 * Tests of the consistency between sync down and the sync up change queue: records saved by a
 * sync down drop the queue entries of the same records (matched on soup name and record id).
 * Network-free: sync down pages come from a fake rest client or are given to the save paths directly.
 */
@RunWith(AndroidJUnit4::class)
class QueueSyncDownConsistencyTest {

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

    // region OVERWRITE / LEAVE_IF_CHANGED (criteria 17, 18, 19)

    @Test
    fun test_givenOverwrite_whenSyncDownOfRecordWithEntries_thenRecordCleanAndItsEntriesGone() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "local1"))
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Phone", "local2"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "localB"))
        SyncQueue.park(store, listOf(queueEntries().getJSONObject(1).getLong(SmartStore.SOUP_ENTRY_ID)))
        serve(serverRecord("001A", "server-a"))

        val sync = runSyncDown(MergeMode.OVERWRITE)

        assertEquals(SyncState.Status.DONE, sync.status)
        val record = findRecord(ACCOUNTS, "001A")!!
        assertEquals("server-a", record.getString("Name"))
        assertFalse(record.getBoolean(SyncTarget.LOCAL))
        assertFalse(record.getBoolean(SyncTarget.LOCALLY_UPDATED))
        val entries = queueEntries()
        assertEquals(1, entries.length())
        assertEquals("001B", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
    }

    @Test
    fun test_givenLeaveIfChanged_whenSyncDownOfDirtyAndCleanRecords_thenDirtyRecordAndEntriesKept() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001C")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "local1"))
        serve(serverRecord("001A", "server-a"), serverRecord("001C", "server-c"))

        val sync = runSyncDown(MergeMode.LEAVE_IF_CHANGED)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("local1", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
        assertEquals("server-c", findRecord(ACCOUNTS, "001C")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenPendingDelete_whenSyncDown_thenOverwriteUndeletesAndLeaveIfChangedKeeps() {
        insertCleanRecord(ACCOUNTS, "001A")
        manager.deleteLocal(ACCOUNTS, "001A")
        serve(serverRecord("001A", "server-a"))

        runSyncDown(MergeMode.LEAVE_IF_CHANGED)
        assertTrue(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCALLY_DELETED))
        assertEquals(1, queueEntries().length())

        runSyncDown(MergeMode.OVERWRITE)
        val record = findRecord(ACCOUNTS, "001A")!!
        assertFalse(record.getBoolean(SyncTarget.LOCALLY_DELETED))
        assertEquals("server-a", record.getString("Name"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenStoreBackedGetIdsToSkipOverride_whenSaveRecords_thenOwnPolicyAndDirtyRecordBothKept() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        insertCleanRecord(ACCOUNTS, "001C")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "local1"))
        // The override reads the store (here: the record of 001B) while the save transaction is open
        val target = object : SoqlSyncDownTarget("SELECT Id FROM Account") {
            override fun getIdsToSkip(syncManager: SyncManager, soupName: String): Set<String> {
                val rows = syncManager.smartStore.query(
                    QuerySpec.buildSmartQuerySpec("SELECT {$soupName:Id} FROM {$soupName} WHERE {$soupName:Id} = '001B'", 10), 0
                )
                return super.getIdsToSkip(syncManager, soupName) + (0 until rows.length()).map { "001B" }
            }
        }
        val records = JSONArray()
            .put(serverRecord("001A", "server-a")).put(serverRecord("001B", "server-b")).put(serverRecord("001C", "server-c"))

        target.saveRecordsToLocalStore(manager, ACCOUNTS, records, 1L, MergeMode.LEAVE_IF_CHANGED)

        assertEquals("local1", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
        assertEquals("server-c", findRecord(ACCOUNTS, "001C")!!.getString("Name"))
        assertNotEquals("server-b", findRecord(ACCOUNTS, "001B")!!.optString("Name"))
    }

    @Test
    fun test_givenSameRecordIdInOtherSoup_whenSyncDown_thenEntryOfOtherSoupKept() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(CONTACTS, "001A")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "x"))
        manager.updateLocal(CONTACTS, "001A", JSONObject().put("Name", "y"))
        serve(serverRecord("001A", "server-a"))

        runSyncDown(MergeMode.OVERWRITE)

        val entries = queueEntries()
        assertEquals(1, entries.length())
        assertEquals(CONTACTS, entries.getJSONObject(0).getString(SyncQueue.SOUP_NAME))
    }

    @Test
    fun test_givenStoreWithoutQueueSoup_whenSyncDown_thenRecordsSaved() {
        store.dropSoup(SyncQueue.QUEUE_SOUP)
        serve(serverRecord("001A", "server-a"))

        val sync = runSyncDown(MergeMode.OVERWRITE)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("server-a", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
    }

    @Test
    fun test_givenLocalCreateEntry_whenSyncDown_thenCreateEntryKept() {
        manager.createLocal(ACCOUNTS, account("local_1"))
        serve(serverRecord("001A", "server-a"))

        runSyncDown(MergeMode.OVERWRITE)

        assertEquals(1, queueEntries().length())
        assertNotNull(findRecord(ACCOUNTS, "local_1"))
    }

    // endregion

    // region Save paths (criteria 20, 23, 25b)

    @Test
    fun test_givenMoreIdsThanChunk_whenSaveRecords_thenAllMatchingEntriesDropped() {
        val n = 620
        val records = JSONArray()
        for (i in 0 until n) {
            insertCleanRecord(ACCOUNTS, "001N$i")
            manager.updateLocal(ACCOUNTS, "001N$i", JSONObject().put("Name", "l$i"))
            records.put(serverRecord("001N$i", "s$i"))
        }
        insertCleanRecord(ACCOUNTS, "001KEEP")
        manager.updateLocal(ACCOUNTS, "001KEEP", JSONObject().put("Name", "keep"))

        SoqlSyncDownTarget("SELECT Id FROM Account").saveRecordsToLocalStore(manager, ACCOUNTS, records, 1L)

        val entries = queueEntries()
        assertEquals(1, entries.length())
        assertEquals("001KEEP", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
    }

    @Test
    fun test_givenQuotesInIds_whenSaveRecords_thenEntriesDropped() {
        insertCleanRecord(ACCOUNTS, "00'1")
        manager.updateLocal(ACCOUNTS, "00'1", JSONObject().put("Name", "l"))

        SoqlSyncDownTarget("SELECT Id FROM Account")
            .saveRecordsToLocalStore(manager, ACCOUNTS, JSONArray().put(serverRecord("00'1", "s")), 1L)

        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCustomIdField_whenSaveRecords_thenEntriesDropped() {
        // The write API needs an indexed Id: the record has both, the target uses MyId
        store.registerSoup(
            "custom",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("MyId", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        store.create(
            "custom",
            JSONObject().put("Id", "m1").put("MyId", "m1").put("attributes", JSONObject().put("type", "Thing"))
                .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
                .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        )
        manager.updateLocal("custom", "m1", JSONObject().put("Name", "l"))
        assertEquals(1, queueEntries().length())
        val target = SoqlSyncDownTarget("MyId", "LastModifiedDate", "SELECT MyId FROM Thing")

        target.saveRecordsToLocalStore(
            manager, "custom",
            JSONArray().put(JSONObject().put("Id", "m1").put("MyId", "m1").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Thing"))),
            1L
        )

        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenCustomIdFieldDifferentFromId_whenSaveRecords_thenEntriesOfReplacedRowDroppedAndOtherRowKept() {
        // Queue entries are keyed by Id; the target saves by MyId. Row 1: Id=A, MyId=B (replaced by the save).
        // Row 2: Id=B, MyId=C (unrelated row whose Id happens to equal the MyId of row 1)
        store.registerSoup(
            "custom",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("MyId", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        fun clean(id: String, myId: String) = JSONObject().put("Id", id).put("MyId", myId).put("attributes", JSONObject().put("type", "Thing"))
            .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
            .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        store.create("custom", clean("A", "B"))
        store.create("custom", clean("B", "C"))
        manager.updateLocal("custom", "A", JSONObject().put("Name", "stale-for-A"))
        manager.updateLocal("custom", "B", JSONObject().put("Name", "edit-for-row-B"))
        val target = SoqlSyncDownTarget("MyId", "LastModifiedDate", "SELECT MyId FROM Thing")

        target.saveRecordsToLocalStore(
            manager, "custom",
            JSONArray().put(JSONObject().put("Id", "A").put("MyId", "B").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Thing"))),
            1L
        )

        val entries = queueEntries()
        assertEquals(1, entries.length())
        assertEquals("B", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertEquals("edit-for-row-B", entries.getJSONObject(0).getJSONObject(SyncQueue.CHANGES).getString("Name"))
    }

    @Test
    fun test_givenNestedIdPath_whenSaveRecords_thenEntriesOfReplacedRowDropped() {
        store.registerSoup(
            "nested",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("Parent.Id", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        store.create(
            "nested",
            JSONObject().put("Id", "A").put("Parent", JSONObject().put("Id", "P1")).put("attributes", JSONObject().put("type", "Thing"))
                .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
                .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        )
        manager.updateLocal("nested", "A", JSONObject().put("Name", "stale"))
        assertEquals(1, queueEntries().length())
        val target = SoqlSyncDownTarget("Parent.Id", "LastModifiedDate", "SELECT Parent.Id FROM Thing")

        target.saveRecordsToLocalStore(
            manager, "nested",
            JSONArray().put(JSONObject().put("Id", "A").put("Parent", JSONObject().put("Id", "P1")).put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Thing"))),
            1L
        )

        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenBriefcaseWithCustomIdField_whenSaveLeaveIfChanged_thenDirtyRowAndEntryKept() {
        store.registerSoup(
            "custom",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("MyId", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        store.create(
            "custom",
            JSONObject().put("Id", "A").put("MyId", "B").put("Name", "n").put("attributes", JSONObject().put("type", "Thing"))
                .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
                .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        )
        manager.updateLocal("custom", "A", JSONObject().put("Name", "local"))
        val target = BriefcaseSyncDownTarget(listOf(BriefcaseObjectInfo("custom", "Thing", listOf("Id", "MyId", "Name"), "MyId")))
        val page = JSONArray().put(
            JSONObject().put("Id", "A").put("MyId", "B").put("Name", "server").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000")
                .put("attributes", JSONObject().put("type", "Thing"))
        )

        target.saveRecordsToLocalStore(manager, "custom", page, 1L, MergeMode.LEAVE_IF_CHANGED)

        val row = store.query(QuerySpec.buildExactQuerySpec("custom", "MyId", "B", null, null, 10), 0).getJSONObject(0)
        assertEquals("local", row.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenBriefcaseSubclassSkippingExtraId_whenSaveLeaveIfChanged_thenExtraIdSkippedToo() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001X")
        val infos = listOf(BriefcaseObjectInfo(ACCOUNTS, "Account", listOf("Id", "Name")))
        val target = object : BriefcaseSyncDownTarget(infos) {
            override fun getIdsToSkip(syncManager: SyncManager, soupName: String): Set<String> =
                super.getIdsToSkip(syncManager, soupName) + "001X" // a clean record the app wants left alone
        }
        val page = JSONArray().put(serverRecord("001A", "s")).put(serverRecord("001X", "sx"))

        target.saveRecordsToLocalStore(manager, ACCOUNTS, page, 1L, MergeMode.LEAVE_IF_CHANGED)

        assertEquals("s", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
        assertEquals("name-001X", findRecord(ACCOUNTS, "001X")!!.getString("Name"))
    }

    @Test
    fun test_givenNestedIdPathAndDirtyRecord_whenSaveLeaveIfChanged_thenRecordAndEntryKept() {
        store.registerSoup(
            "nested",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("Parent.Id", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        store.create(
            "nested",
            JSONObject().put("Id", "A").put("Parent", JSONObject().put("Id", "P1")).put("Name", "n").put("attributes", JSONObject().put("type", "Thing"))
                .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
                .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        )
        manager.updateLocal("nested", "A", JSONObject().put("Name", "local"))
        val target = SoqlSyncDownTarget("Parent.Id", "LastModifiedDate", "SELECT Parent.Id FROM Thing")

        target.saveRecordsToLocalStore(
            manager, "nested",
            JSONArray().put(JSONObject().put("Id", "A").put("Parent", JSONObject().put("Id", "P1")).put("Name", "server").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Thing"))),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        val row = store.query(QuerySpec.buildExactQuerySpec("nested", "Parent.Id", "P1", null, null, 10), 0).getJSONObject(0)
        assertEquals("local", row.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenEmptyCustomKey_whenSaveRecords_thenEntriesOfReplacedRowDropped() {
        store.registerSoup(
            "custom",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("MyId", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        store.create(
            "custom",
            JSONObject().put("Id", "A").put("MyId", "").put("attributes", JSONObject().put("type", "Thing"))
                .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
                .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        )
        manager.updateLocal("custom", "A", JSONObject().put("Name", "stale"))
        assertEquals(1, queueEntries().length())
        val target = SoqlSyncDownTarget("MyId", "LastModifiedDate", "SELECT MyId FROM Thing")

        target.saveRecordsToLocalStore(
            manager, "custom",
            JSONArray().put(JSONObject().put("Id", "A").put("MyId", "").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Thing"))),
            1L
        )

        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenSameCustomKeyInOtherSoupDirty_whenBriefcaseSaveLeaveIfChanged_thenCleanRecordSaved() {
        for (soup in listOf("bacc", "bcon")) {
            store.registerSoup(
                soup,
                arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("Key", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
            )
        }
        fun row(id: String, type: String) = JSONObject().put("Id", id).put("Key", "42").put("Name", "n").put("attributes", JSONObject().put("type", type))
            .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
            .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        store.create("bacc", row("001A", "Account"))
        store.create("bcon", row("003C", "Contact"))
        manager.updateLocal("bacc", "001A", JSONObject().put("Name", "local")) // dirty Account with Key 42
        val target = BriefcaseSyncDownTarget(
            listOf(
                BriefcaseObjectInfo("bacc", "Account", listOf("Id", "Key", "Name"), "Key"),
                BriefcaseObjectInfo("bcon", "Contact", listOf("Id", "Key", "Name"), "Key")
            )
        )
        fun server(id: String, type: String) = JSONObject().put("Id", id).put("Key", "42").put("Name", "server")
            .put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", type))

        target.saveRecordsToLocalStore(manager, "bacc", JSONArray().put(server("001A", "Account")).put(server("003C", "Contact")), 1L, MergeMode.LEAVE_IF_CHANGED)

        val acc = store.query(QuerySpec.buildExactQuerySpec("bacc", "Key", "42", null, null, 10), 0).getJSONObject(0)
        val con = store.query(QuerySpec.buildExactQuerySpec("bcon", "Key", "42", null, null, 10), 0).getJSONObject(0)
        assertEquals("local", acc.getString("Name"))
        assertEquals("server", con.getString("Name"))
    }

    @Test
    fun test_givenLocalAccountCreateMatchedByCustomKey_whenSaveRecords_thenDependantEntriesPointToServerId() {
        store.registerSoup(
            "ext",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("ExtId__c", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        manager.createLocal("ext", JSONObject().put("Id", "local_a").put("ExtId__c", "X").put("attributes", JSONObject().put("type", "Account")))
        manager.createLocal(CONTACTS, JSONObject().put("Id", "local_c").put("LastName", "l").put("AccountId", "local_a").put("attributes", JSONObject().put("type", "Contact")))
        assertEquals(2, queueEntries().length())
        val target = SoqlSyncDownTarget("ExtId__c", "LastModifiedDate", "SELECT ExtId__c FROM Account")

        target.saveRecordsToLocalStore(
            manager, "ext",
            JSONArray().put(JSONObject().put("Id", "001S").put("ExtId__c", "X").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Account"))),
            1L
        )

        val entries = queueEntries()
        assertEquals(1, entries.length())
        assertEquals("local_c", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertEquals("001S", entries.getJSONObject(0).getJSONObject(SyncQueue.CHANGES).getString("AccountId"))
    }

    @Test
    fun test_givenLocalCreateAndRecordCarryingItsSoupEntryIdWithOtherId_whenSaveRecords_thenCreateDroppedAndDependantsRepointed() {
        manager.createLocal(ACCOUNTS, JSONObject().put("Id", "local_a").put("Name", "l").put("attributes", JSONObject().put("type", "Account")))
        manager.createLocal(CONTACTS, JSONObject().put("Id", "local_c").put("LastName", "l").put("AccountId", "local_a").put("attributes", JSONObject().put("type", "Contact")))
        assertEquals(2, queueEntries().length())
        val rowId = findRecord(ACCOUNTS, "local_a")!!.getLong(SmartStore.SOUP_ENTRY_ID)
        val target = SoqlSyncDownTarget("SELECT Id FROM Account")

        // A custom target on the default Id field replaces the local row: the record carries the row's soup entry id
        target.saveRecordsToLocalStore(
            manager, ACCOUNTS,
            JSONArray().put(serverRecord("001S", "server-a").put(SmartStore.SOUP_ENTRY_ID, rowId)),
            1L
        )

        val entries = queueEntries()
        assertEquals(1, entries.length())
        assertEquals("local_c", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
        assertEquals("001S", entries.getJSONObject(0).getJSONObject(SyncQueue.CHANGES).getString("AccountId"))
    }

    @Test
    fun test_givenLocalCreateAndRecordCarryingItsSoupEntryIdWithOtherId_whenSaveRecordsLeaveIfChanged_thenRowAndCreateKept() {
        manager.createLocal(ACCOUNTS, JSONObject().put("Id", "local_a").put("Name", "l").put("attributes", JSONObject().put("type", "Account")))
        val rowId = findRecord(ACCOUNTS, "local_a")!!.getLong(SmartStore.SOUP_ENTRY_ID)

        SoqlSyncDownTarget("SELECT Id FROM Account").saveRecordsToLocalStore(
            manager, ACCOUNTS,
            JSONArray().put(serverRecord("001S", "server-a").put(SmartStore.SOUP_ENTRY_ID, rowId)),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        assertEquals("l", findRecord(ACCOUNTS, "local_a")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenNumericCustomKeyWrittenAsDouble_whenSaveRecordsLeaveIfChanged_thenDirtyRowSkipped() {
        store.registerSoup(
            "kint",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("Key__c", SmartStore.Type.integer), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        manager.createLocal("kint", JSONObject().put("Id", "local_k").put("Key__c", 42).put("Name", "local").put("attributes", JSONObject().put("type", "Account")))
        val target = SoqlSyncDownTarget("Key__c", "LastModifiedDate", "SELECT Key__c FROM Account")

        target.saveRecordsToLocalStore(
            manager, "kint",
            JSONArray().put(serverRecord("001S", "server").put("Key__c", 42.0)),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        assertEquals(1, queueEntries().length())
        assertEquals("local", store.query(QuerySpec.buildAllQuerySpec("kint", "Id", QuerySpec.Order.ascending, 10), 0).getJSONObject(0).getString("Name"))
    }

    @Test
    fun test_givenDirtyRowWhoseJsonKeyDiffersFromItsIntegerIndex_whenSaveRecordsLeaveIfChanged_thenRowSkippedByIdentity() {
        store.registerSoup(
            "kint",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("Key__c", SmartStore.Type.integer), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        manager.createLocal("kint", JSONObject().put("Id", "local_k").put("Key__c", 42.5).put("Name", "local").put("attributes", JSONObject().put("type", "Account")))
        val target = SoqlSyncDownTarget("Key__c", "LastModifiedDate", "SELECT Key__c FROM Account")

        target.saveRecordsToLocalStore(
            manager, "kint",
            JSONArray().put(serverRecord("001S", "server").put("Key__c", 42.0)),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        assertEquals(1, queueEntries().length())
        assertEquals("local", store.query(QuerySpec.buildAllQuerySpec("kint", "Id", QuerySpec.Order.ascending, 10), 0).getJSONObject(0).getString("Name"))
    }

    @Test
    fun test_givenDirtyChildWithoutTheCustomKey_whenParentChildrenSaveLeaveIfChanged_thenSaveGoesOn() {
        store.registerSoup(
            "ckids",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("Key__c", SmartStore.Type.string), IndexSpec("AccountId", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        manager.createLocal("ckids", JSONObject().put("Id", "local_c").put("LastName", "l").put("AccountId", "001B").put("attributes", JSONObject().put("type", "Contact")))
        val target = ParentChildrenSyncDownTarget(
            ParentInfo("Account", ACCOUNTS),
            listOf("Id", "Name"),
            "",
            ChildrenInfo("Contact", "Contacts", "ckids", "AccountId", "Key__c"),
            listOf("Id", "Name", "Key__c"),
            ParentChildrenSyncTargetHelper.RelationshipType.LOOKUP
        )

        target.saveRecordsToLocalStore(
            manager, ACCOUNTS,
            JSONArray().put(serverRecord("001A", "server-a").put("Contacts", JSONArray().put(serverRecord("003C", "server-c", "Contact").put("Key__c", "k1")))),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        assertEquals("server-a", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenChildMovedToOtherParentLocally_whenParentChildrenSaveLeaveIfChanged_thenIncomingTreeOfOldParentSkipped() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        store.create(
            CONTACTS,
            JSONObject().put("Id", "003C").put("Name", "name-003C").put("AccountId", "001A").put("attributes", JSONObject().put("type", "Contact"))
                .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
                .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        )
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "001B")) // reparented, not sent yet
        val target = ParentChildrenSyncDownTarget(
            ParentInfo("Account", ACCOUNTS),
            listOf("Id", "Name"),
            "",
            ChildrenInfo("Contact", "Contacts", CONTACTS, "AccountId"),
            listOf("Id", "Name"),
            ParentChildrenSyncTargetHelper.RelationshipType.LOOKUP
        )

        target.saveRecordsToLocalStore(
            manager, ACCOUNTS,
            JSONArray().put(serverRecord("001A", "server-a").put("Contacts", JSONArray().put(serverRecord("003C", "server-c", "Contact")))),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        assertEquals("001B", findRecord(CONTACTS, "003C")!!.getString("AccountId"))
        assertEquals("name-001A", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenSoupWithUnindexedLocalFlag_whenLeaveIfChangedSaveOfDirtyRecord_thenEditAndEntryKept() {
        store.registerSoup("nolocal", arrayOf(IndexSpec("Id", SmartStore.Type.string)))
        store.create("nolocal", JSONObject().put("Id", "001A").put("Name", "name-001A").put("attributes", JSONObject().put("type", "Account"))
            .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false).put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false))
        manager.updateLocal("nolocal", "001A", JSONObject().put("Name", "local"))
        val target = SoqlSyncDownTarget("SELECT Id FROM Account")

        target.saveRecordsToLocalStore(manager, "nolocal", JSONArray().put(serverRecord("001A", "server")), 1L, MergeMode.LEAVE_IF_CHANGED)

        val row = store.query(QuerySpec.buildExactQuerySpec("nolocal", "Id", "001A", null, null, 10), 0).getJSONObject(0)
        assertEquals("local", row.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenParentChildrenSubclassOverridingGetIdsToSkip_whenDirtyChildAndLeaveIfChanged_thenOverrideUsedAsIs() {
        insertCleanRecord(ACCOUNTS, "001A")
        store.create(
            CONTACTS,
            JSONObject().put("Id", "003C").put("Name", "name-003C").put("AccountId", "001A").put("attributes", JSONObject().put("type", "Contact"))
                .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
                .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        )
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("Name", "local-c"))
        val target = object : ParentChildrenSyncDownTarget(
            ParentInfo("Account", ACCOUNTS),
            listOf("Id", "Name"),
            "",
            ChildrenInfo("Contact", "Contacts", CONTACTS, "AccountId"),
            listOf("Id", "Name"),
            ParentChildrenSyncTargetHelper.RelationshipType.LOOKUP
        ) {
            override fun getIdsToSkip(syncManager: SyncManager, soupName: String): Set<String> = emptySet()
        }

        target.saveRecordsToLocalStore(
            manager, ACCOUNTS,
            JSONArray().put(serverRecord("001A", "server-a").put("Contacts", JSONArray().put(serverRecord("003C", "server-c", "Contact")))),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        assertEquals("server-a", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
    }

    @Test
    fun test_givenStoreWithoutQueueSoup_whenCustomKeySaveReplacesLegacyLocalRow_thenSaved() {
        store.registerSoup(
            "ext",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("ExtId__c", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        store.create("ext", JSONObject().put("Id", "local_a").put("ExtId__c", "X").put("attributes", JSONObject().put("type", "Account")).put(SyncTarget.LOCAL, true))
        store.dropSoup(SyncQueue.QUEUE_SOUP)
        val target = SoqlSyncDownTarget("ExtId__c", "LastModifiedDate", "SELECT ExtId__c FROM Account")

        target.saveRecordsToLocalStore(
            manager, "ext",
            JSONArray().put(JSONObject().put("Id", "001S").put("ExtId__c", "X").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Account"))),
            1L
        )

        assertEquals(1, store.query(QuerySpec.buildExactQuerySpec("ext", "Id", "001S", null, null, 10), 0).length())
    }

    @Test
    fun test_givenIncomingRecordCarriesPlaceholderRowIdAndIdOfAnotherRow_whenSave_thenSavedToTheRowThatHoldsTheId() {
        insertCleanRecord(ACCOUNTS, "001A")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "local"))
        val placeholder = store.create(ACCOUNTS, JSONObject().put("Name", "placeholder").put("attributes", JSONObject().put("type", "Account")))
        val target = SoqlSyncDownTarget("SELECT Id FROM Account")

        target.saveRecordsToLocalStore(
            manager, ACCOUNTS,
            JSONArray().put(serverRecord("001A", "server").put(SmartStore.SOUP_ENTRY_ID, placeholder.getLong(SmartStore.SOUP_ENTRY_ID))),
            1L
        )

        // The save went to the row that holds the Id (the server wins under OVERWRITE, its edit is dropped): no two rows share the Id
        assertEquals(0, queueEntries().length())
        assertEquals("server", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
        assertEquals(1, store.query(QuerySpec.buildExactQuerySpec(ACCOUNTS, "Id", "001A", null, null, 10), 0).length())
    }

    @Test
    fun test_givenPlaceholderRowIdAndIdOfAnotherRow_whenSaveThenSyncUp_thenEditReplays() {
        insertCleanRecord(ACCOUNTS, "001A")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "local"))
        val placeholder = store.create(ACCOUNTS, JSONObject().put("Name", "placeholder").put("attributes", JSONObject().put("type", "Account")))
        SoqlSyncDownTarget("SELECT Id FROM Account").saveRecordsToLocalStore(
            manager, ACCOUNTS,
            JSONArray().put(serverRecord("001A", "server").put(SmartStore.SOUP_ENTRY_ID, placeholder.getLong(SmartStore.SOUP_ENTRY_ID))),
            1L, MergeMode.LEAVE_IF_CHANGED
        )
        // The row that holds the Id has an edit: left alone, its entry kept
        assertEquals(1, queueEntries().length())
        assertEquals(1, store.query(QuerySpec.buildExactQuerySpec(ACCOUNTS, "Id", "001A", null, null, 10), 0).length())

        val sync = manager.createSyncUp(QueueSyncUpTarget(), SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        val result = waitTerminal(callbacks, sync.id)

        assertEquals(SyncState.Status.DONE, result.status)
        assertEquals(0, queueEntries().length())
    }

    private fun clashSetup(): Pair<Long, SoqlSyncDownTarget> {
        store.registerSoup(
            "ext",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("ExtId__c", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        fun row(id: String, ext: String) = store.create(
            "ext",
            JSONObject().put("Id", id).put("ExtId__c", ext).put("Name", "n-$id").put("attributes", JSONObject().put("type", "Account"))
                .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false).put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        )
        val a = row("001A", "A")
        row("001B", "B")
        manager.updateLocal("ext", "001B", JSONObject().put("Name", "local-b"))
        return a.getLong(SmartStore.SOUP_ENTRY_ID) to SoqlSyncDownTarget("ExtId__c", "LastModifiedDate", "SELECT ExtId__c FROM Account")
    }

    private fun clashRecord(rowA: Long) = JSONObject().put("Id", "001B").put("ExtId__c", "NEW").put("Name", "server").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000")
        .put("attributes", JSONObject().put("type", "Account")).put(SmartStore.SOUP_ENTRY_ID, rowA)

    private fun rowsWithId(id: String) = store.query(QuerySpec.buildExactQuerySpec("ext", "Id", id, null, null, 10), 0).length()

    @Test
    fun test_givenTargetKeyedByOtherFieldAndClashingRow_whenOverwriteSave_thenNoDuplicateId() {
        val (a, target) = clashSetup()

        target.saveRecordsToLocalStore(manager, "ext", JSONArray().put(clashRecord(a)), 1L)

        assertEquals(1, rowsWithId("001B"))
        assertEquals(1, rowsWithId("001A"))
    }

    @Test
    fun test_givenTargetKeyedByOtherFieldAndClashingRow_whenLeaveIfChangedSaveThenSyncUp_thenDirtyRowSkippedAndEditReplays() {
        val (a, target) = clashSetup()

        target.saveRecordsToLocalStore(manager, "ext", JSONArray().put(clashRecord(a)), 1L, MergeMode.LEAVE_IF_CHANGED)

        assertEquals(1, rowsWithId("001B"))
        assertEquals(1, queueEntries().length())
        val sync = manager.createSyncUp(QueueSyncUpTarget(), SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        assertEquals(SyncState.Status.DONE, waitTerminal(callbacks, sync.id).status)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenTargetKeyedByOtherFieldAndNoCarriedRowId_whenOverwriteSave_thenNoDuplicateId() {
        val (_, target) = clashSetup()

        target.saveRecordsToLocalStore(manager, "ext", JSONArray().put(clashRecord(0L).also { it.remove(SmartStore.SOUP_ENTRY_ID) }), 1L)

        assertEquals(1, rowsWithId("001B"))
    }

    @Test
    fun test_givenTargetKeyedByOtherFieldAndNoCarriedRowId_whenLeaveIfChangedSaveThenSyncUp_thenDirtyRowSkippedAndEditReplays() {
        val (_, target) = clashSetup()

        target.saveRecordsToLocalStore(manager, "ext", JSONArray().put(clashRecord(0L).also { it.remove(SmartStore.SOUP_ENTRY_ID) }), 1L, MergeMode.LEAVE_IF_CHANGED)

        assertEquals(1, rowsWithId("001B"))
        assertEquals(1, queueEntries().length())
        val sync = manager.createSyncUp(QueueSyncUpTarget(), SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        assertEquals(SyncState.Status.DONE, waitTerminal(callbacks, sync.id).status)
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenUniqueKeyMovedToIdHolderRow_whenOverwriteSave_thenNoTwoRowsShareKeyOrId() {
        val (_, target) = clashSetup()
        // The server moved the key of 001A to 001B (the incoming record has no soup entry id)
        val moved = clashRecord(0L).also { it.remove(SmartStore.SOUP_ENTRY_ID); it.put("ExtId__c", "A") }

        target.saveRecordsToLocalStore(manager, "ext", JSONArray().put(moved), 1L)

        assertEquals(1, rowsWithId("001B"))
        assertEquals(1, store.query(QuerySpec.buildExactQuerySpec("ext", "ExtId__c", "A", null, null, 10), 0).length())
    }

    @Test
    fun test_givenBriefcaseCustomKeyAndOverrideSkippingSalesforceId_whenSaveLeaveIfChanged_thenRecordSkipped() {
        store.registerSoup(
            "custom",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("MyId", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        store.create(
            "custom",
            JSONObject().put("Id", "001S").put("MyId", "KEY").put("Name", "n").put("attributes", JSONObject().put("type", "Thing"))
                .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
                .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        )
        val target = object : BriefcaseSyncDownTarget(listOf(BriefcaseObjectInfo("custom", "Thing", listOf("Id", "MyId", "Name"), "MyId"))) {
            override fun getIdsToSkip(syncManager: SyncManager, soupName: String): Set<String> = setOf("001S")
        }
        val page = JSONArray().put(
            JSONObject().put("Id", "001S").put("MyId", "KEY").put("Name", "server").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000")
                .put("attributes", JSONObject().put("type", "Thing"))
        )

        target.saveRecordsToLocalStore(manager, "custom", page, 1L, MergeMode.LEAVE_IF_CHANGED)

        assertEquals("n", store.query(QuerySpec.buildExactQuerySpec("custom", "MyId", "KEY", null, null, 10), 0).getJSONObject(0).getString("Name"))
    }

    private fun registerSoupWith(soup: String, vararg extra: IndexSpec) = store.registerSoup(
        soup, arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string), *extra)
    )

    private fun cleanRow(soup: String, id: String, fill: JSONObject.() -> Unit) = store.create(
        soup,
        JSONObject().put("Id", id).put("Name", "n-$id").put("attributes", JSONObject().put("type", "Account"))
            .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false).put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
            .also(fill)
    )

    @Test
    fun test_givenIntegerKeyDirtyRowAndIncomingOtherRowWithEquivalentKey_whenLeaveIfChangedSave_thenDirtyRowKeyKept() {
        registerSoupWith("int", IndexSpec("Num__c", SmartStore.Type.integer))
        cleanRow("int", "001A") { put("Num__c", 42) }
        cleanRow("int", "001B") { put("Num__c", 7) }
        manager.updateLocal("int", "001A", JSONObject().put("Name", "local"))
        val target = SoqlSyncDownTarget("Num__c", "LastModifiedDate", "SELECT Num__c FROM Account")

        target.saveRecordsToLocalStore(
            manager, "int",
            JSONArray().put(JSONObject().put("Id", "001B").put("Num__c", 42.0).put("Name", "server").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Account"))),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        val a = store.query(QuerySpec.buildExactQuerySpec("int", "Id", "001A", null, null, 10), 0).getJSONObject(0)
        assertEquals(42, a.getInt("Num__c"))
        assertEquals("local", a.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenDottedKeyMovedToIdHolderRow_whenOverwriteSave_thenNoTwoRowsShareKey() {
        registerSoupWith("dot", IndexSpec("Parent.Id", SmartStore.Type.string))
        cleanRow("dot", "001A") { put("Parent", JSONObject().put("Id", "P1")) }
        cleanRow("dot", "001B") { put("Parent", JSONObject().put("Id", "P2")) }
        val target = SoqlSyncDownTarget("Parent.Id", "LastModifiedDate", "SELECT Parent.Id FROM Account")

        target.saveRecordsToLocalStore(
            manager, "dot",
            JSONArray().put(JSONObject().put("Id", "001B").put("Parent", JSONObject().put("Id", "P1")).put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Account"))),
            1L
        )

        assertEquals(1, store.query(QuerySpec.buildExactQuerySpec("dot", "Parent.Id", "P1", null, null, 10), 0).length())
        assertEquals(1, store.query(QuerySpec.buildExactQuerySpec("dot", "Id", "001B", null, null, 10), 0).length())
    }

    @Test
    fun test_givenRowAndEditUnderFifteenCharId_whenOverwriteSaveCarriesEighteenCharId_thenOneRowAndEditDropped() {
        insertCleanRecord(ACCOUNTS, "001A00000000001")
        manager.updateLocal(ACCOUNTS, "001A00000000001", JSONObject().put("Name", "local"))

        SoqlSyncDownTarget("SELECT Id FROM Account").saveRecordsToLocalStore(
            manager, ACCOUNTS, JSONArray().put(serverRecord("001A00000000001IAA", "server")), 1L
        )

        assertEquals(1, store.query(QuerySpec.buildAllQuerySpec(ACCOUNTS, "Id", QuerySpec.Order.ascending, 10), 0).length())
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenOverrideReturningOldKey_whenIncomingNewKeyNamesOldRow_thenSaved() {
        store.registerSoup(
            "ext",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("ExtId__c", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        val row = store.create("ext", JSONObject().put("Id", "001O").put("ExtId__c", "OLD").put("Name", "old").put("attributes", JSONObject().put("type", "Account")).put(SyncTarget.LOCAL, false))
        val target = object : SoqlSyncDownTarget("ExtId__c", "LastModifiedDate", "SELECT ExtId__c FROM Account") {
            override fun getIdsToSkip(syncManager: SyncManager, soupName: String): Set<String> = setOf("OLD")
        }

        target.saveRecordsToLocalStore(
            manager, "ext",
            JSONArray().put(
                JSONObject().put("Id", "001O").put("ExtId__c", "NEW").put("Name", "new").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000")
                    .put("attributes", JSONObject().put("type", "Account")).put(SmartStore.SOUP_ENTRY_ID, row.getLong(SmartStore.SOUP_ENTRY_ID))
            ),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        assertEquals("new", store.retrieve("ext", row.getLong(SmartStore.SOUP_ENTRY_ID)).getJSONObject(0).getString("Name"))
    }

    @Test
    fun test_givenLocalIdUsedInTwoSoups_whenCustomKeySaveReplacesOneRow_thenReferencesNotRemapped() {
        for (soup in listOf("ext", "ext2")) {
            store.registerSoup(
                soup,
                arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("ExtId__c", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
            )
        }
        // Legacy store: the same local id in two soups (createLocal refuses it)
        manager.createLocal("ext", JSONObject().put("Id", "local_a").put("ExtId__c", "X").put("attributes", JSONObject().put("type", "Contact")))
        store.create("ext2", JSONObject().put("Id", "local_a").put("ExtId__c", "Y").put("attributes", JSONObject().put("type", "Contact")).put(SyncTarget.LOCAL, true))
        manager.createLocal(CONTACTS, JSONObject().put("Id", "local_c").put("LastName", "l").put("ReportsToId", "local_a").put("attributes", JSONObject().put("type", "Contact")))
        val target = SoqlSyncDownTarget("ExtId__c", "LastModifiedDate", "SELECT ExtId__c FROM Contact")

        target.saveRecordsToLocalStore(
            manager, "ext",
            JSONArray().put(JSONObject().put("Id", "003S").put("ExtId__c", "X").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Contact"))),
            1L
        )

        // Which of the two records the reference means is unknown: it is left alone
        val ref = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }
            .first { it.getString(SyncQueue.RECORD_ID) == "local_c" }
        assertEquals("local_a", ref.getJSONObject(SyncQueue.CHANGES).getString("ReportsToId"))
    }

    @Test
    fun test_givenSubclassOverridingGetIdsToSkipToRelaxIt_whenBriefcaseSaveLeaveIfChanged_thenOverrideUsedAsIs() {
        insertCleanRecord(ACCOUNTS, "001A")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "local"))
        val infos = listOf(BriefcaseObjectInfo(ACCOUNTS, "Account", listOf("Id", "Name")))
        val target = object : BriefcaseSyncDownTarget(infos) {
            override fun getIdsToSkip(syncManager: SyncManager, soupName: String): Set<String> = emptySet()
        }

        target.saveRecordsToLocalStore(manager, ACCOUNTS, JSONArray().put(serverRecord("001A", "server")), 1L, MergeMode.LEAVE_IF_CHANGED)

        assertEquals("server", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
    }

    @Test
    fun test_givenTwoLocalRowsReplacedByOnePage_whenCreateReferencesBoth_thenExternalIdStaysPlainCreate() {
        store.registerSoup(
            "ext",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("ExtId__c", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        manager.createLocal("ext", JSONObject().put("Id", "local_a").put("ExtId__c", "X").put("attributes", JSONObject().put("type", "Account")))
        manager.createLocal("ext", JSONObject().put("Id", "local_b").put("ExtId__c", "Z").put("attributes", JSONObject().put("type", "Account")))
        // One CREATE refers to the first local id in a lookup and to the second in its external id field
        manager.createLocal(CONTACTS, JSONObject().put("Id", "local_c").put("LastName", "l").put("ReportsToId", "local_a").put("ExtId__c", "local_b").put("attributes", JSONObject().put("type", "Contact")))
        val target = SoqlSyncDownTarget("ExtId__c", "LastModifiedDate", "SELECT ExtId__c FROM Account")

        target.saveRecordsToLocalStore(
            manager, "ext",
            JSONArray()
                .put(JSONObject().put("Id", "001S").put("ExtId__c", "X").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Account")))
                .put(JSONObject().put("Id", "001T").put("ExtId__c", "Z").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Account"))),
            1L
        )

        val entry = (0 until queueEntries().length()).map { queueEntries().getJSONObject(it) }.first { it.getString(SyncQueue.RECORD_ID) == "local_c" }
        assertEquals("001S", entry.getJSONObject(SyncQueue.CHANGES).getString("ReportsToId"))
        assertEquals("001T", entry.getJSONObject(SyncQueue.CHANGES).getString("ExtId__c"))
        // The external id field held a local id: still a plain create, not an upsert on the server id
        assertNull(QueueSyncUpTarget("ExtId__c").entryUpsertExternalId(entry))
    }

    @Test
    fun test_givenPlainCreateWithLocalIdAsExternalId_whenCustomKeySaveReplacesTheLocalRow_thenCreateStaysPlain() {
        store.registerSoup(
            "ext",
            arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("ExtId__c", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
        )
        manager.createLocal("ext", JSONObject().put("Id", "local_a").put("ExtId__c", "X").put("attributes", JSONObject().put("type", "Account")))
        manager.createLocal(CONTACTS, JSONObject().put("Id", "local_c").put("LastName", "l").put("ExtId__c", "local_a").put("attributes", JSONObject().put("type", "Contact")))
        val target = SoqlSyncDownTarget("ExtId__c", "LastModifiedDate", "SELECT ExtId__c FROM Account")

        target.saveRecordsToLocalStore(
            manager, "ext",
            JSONArray().put(JSONObject().put("Id", "001S").put("ExtId__c", "X").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Account"))),
            1L
        )

        val entry = queueEntries().getJSONObject(0)
        assertEquals("001S", entry.getJSONObject(SyncQueue.CHANGES).getString("ExtId__c"))
        // Not an upsert on 001S: it could modify an existing record
        assertNull(QueueSyncUpTarget("ExtId__c").entryUpsertExternalId(entry))
    }

    @Test
    fun test_givenSubclassOverridingGetIdsToSkipAndSameKeyDirtyInOtherSoup_whenBriefcaseSaveLeaveIfChanged_thenExplicitSkipKept() {
        for (soup in listOf("bacc", "bcon")) {
            store.registerSoup(
                soup,
                arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec("Key", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string))
            )
        }
        fun row(id: String, type: String) = JSONObject().put("Id", id).put("Key", "42").put("Name", "n").put("attributes", JSONObject().put("type", type))
            .put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_CREATED, false)
            .put(SyncTarget.LOCALLY_UPDATED, false).put(SyncTarget.LOCALLY_DELETED, false)
        store.create("bacc", row("001A", "Account"))
        store.create("bcon", row("003C", "Contact"))
        manager.updateLocal("bacc", "001A", JSONObject().put("Name", "local")) // dirty Account with Key 42
        val infos = listOf(
            BriefcaseObjectInfo("bacc", "Account", listOf("Id", "Key", "Name"), "Key"),
            BriefcaseObjectInfo("bcon", "Contact", listOf("Id", "Key", "Name"), "Key")
        )
        val target = object : BriefcaseSyncDownTarget(infos) {
            override fun getIdsToSkip(syncManager: SyncManager, soupName: String): Set<String> = super.getIdsToSkip(syncManager, soupName) + "42"
        }

        target.saveRecordsToLocalStore(
            manager, "bacc",
            JSONArray().put(JSONObject().put("Id", "003C").put("Key", "42").put("Name", "server").put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Contact"))),
            1L, MergeMode.LEAVE_IF_CHANGED
        )

        val con = store.query(QuerySpec.buildExactQuerySpec("bcon", "Key", "42", null, null, 10), 0).getJSONObject(0)
        assertEquals("n", con.getString("Name"))
    }

    @Test
    fun test_givenDirtyRecordWithEntry_whenCleanGhosts_thenRecordAndEntryKept() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        insertCleanRecord(ACCOUNTS, "001C")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "l"))
        // The server only knows A anymore
        serve(serverRecord("001A", "server-a"))

        val removed = SoqlSyncDownTarget("SELECT Id FROM Account").cleanGhosts(manager, ACCOUNTS, 1L)

        assertEquals(1, removed) // C only
        assertNotNull(findRecord(ACCOUNTS, "001B"))
        assertNull(findRecord(ACCOUNTS, "001C"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenLeaveIfChanged_whenParentChildrenWithDirtyChild_thenTreeAndEntriesKept() {
        insertCleanRecord(ACCOUNTS, "001P")
        insertCleanRecord(CONTACTS, "003C")
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("Name", "local-child").put("AccountId", "001P"))
        val tree = serverRecord("001P", "server-p").put(
            "Contacts",
            JSONObject().put("totalSize", 1).put("done", true).put("records", JSONArray().put(serverRecord("003C", "server-c", "Contact")))
        )
        client.responder = { if (it.method.name == "GET") Reply(200, JSONObject().put("totalSize", 1).put("done", true).put("records", JSONArray().put(tree)).toString()) else null }
        val target = ParentChildrenSyncDownTarget(
            ParentInfo("Account", ACCOUNTS),
            listOf("Id", "Name"),
            "",
            ChildrenInfo("Contact", "Contacts", CONTACTS, "AccountId"),
            listOf("Id", "Name"),
            ParentChildrenSyncTargetHelper.RelationshipType.LOOKUP
        )

        val sync = manager.createSyncDown(target, SyncOptions.optionsForSyncDown(MergeMode.LEAVE_IF_CHANGED), ACCOUNTS, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        val result = waitTerminal(callbacks, sync.id)

        assertEquals(SyncState.Status.DONE, result.status)
        assertEquals("local-child", findRecord(CONTACTS, "003C")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenBriefcaseWithDirtyRecordInSecondSoup_whenIdsToSkip_thenDirtyIdListedAndEntryKept() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(CONTACTS, "003C")
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("Name", "l"))
        val target = BriefcaseSyncDownTarget(
            listOf(
                BriefcaseObjectInfo(ACCOUNTS, "Account", listOf("Id", "Name")),
                BriefcaseObjectInfo(CONTACTS, "Contact", listOf("Id", "Name"))
            )
        )

        val skipped = target.getIdsToSkip(manager, ACCOUNTS)
        // What the sync down task saves: the page without the skipped ids
        val page = JSONArray().put(serverRecord("001A", "s")).put(serverRecord("003C", "sc", "Contact"))
        val toSave = JSONArray()
        for (i in 0 until page.length()) if (!skipped.contains(page.getJSONObject(i).getString("Id"))) toSave.put(page.getJSONObject(i))
        target.saveRecordsToLocalStore(manager, ACCOUNTS, toSave, 1L)

        assertEquals(setOf("003C"), skipped)
        assertEquals(1, queueEntries().length())
        assertEquals("name-003C".let { "l" }, findRecord(CONTACTS, "003C")!!.getString("Name"))
    }

    @Test
    fun test_givenParentChildrenTree_whenSaveRecords_thenEntriesDroppedInRightSoups() {
        insertCleanRecord(ACCOUNTS, "001P")
        insertCleanRecord(CONTACTS, "003C")
        insertCleanRecord(ACCOUNTS, "003C") // same id in the parent soup: must stay
        manager.updateLocal(ACCOUNTS, "001P", JSONObject().put("Name", "l"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("Name", "l"))
        manager.updateLocal(ACCOUNTS, "003C", JSONObject().put("Name", "l"))
        val target = ParentChildrenSyncDownTarget(
            ParentInfo("Account", ACCOUNTS),
            listOf("Id", "Name"),
            null,
            ChildrenInfo("Contact", "Contacts", CONTACTS, "AccountId"),
            listOf("Id", "Name"),
            ParentChildrenSyncTargetHelper.RelationshipType.LOOKUP
        )
        val tree = serverRecord("001P", "s").put("Contacts", JSONArray().put(serverRecord("003C", "sc", "Contact")))

        target.saveRecordsToLocalStore(manager, ACCOUNTS, JSONArray().put(tree), 1L)

        val entries = queueEntries()
        assertEquals(1, entries.length())
        assertEquals(ACCOUNTS, entries.getJSONObject(0).getString(SyncQueue.SOUP_NAME))
        assertEquals("003C", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
    }

    @Test
    fun test_givenBriefcaseRecords_whenSaveRecords_thenEntriesDroppedPerSoup() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(CONTACTS, "003C")
        insertCleanRecord(CONTACTS, "001A") // same id, other soup, not saved: must stay
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "l"))
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("Name", "l"))
        manager.updateLocal(CONTACTS, "001A", JSONObject().put("Name", "l"))
        val target = BriefcaseSyncDownTarget(
            listOf(
                BriefcaseObjectInfo(ACCOUNTS, "Account", listOf("Id", "Name")),
                BriefcaseObjectInfo(CONTACTS, "Contact", listOf("Id", "Name"))
            )
        )
        val records = JSONArray().put(serverRecord("001A", "s")).put(serverRecord("003C", "sc", "Contact"))

        target.saveRecordsToLocalStore(manager, ACCOUNTS, records, 1L)

        val entries = queueEntries()
        assertEquals(1, entries.length())
        assertEquals(CONTACTS, entries.getJSONObject(0).getString(SyncQueue.SOUP_NAME))
        assertEquals("001A", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
    }

    // endregion

    // region Replay after the drop (criterion 25)

    @Test
    fun test_givenEntryDroppedDuringReplay_whenReplayReachesIt_thenSkippedWithoutRequest() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "a"))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "b"))
        client.onRequest = { SyncQueue.dropEntries(store, ACCOUNTS, listOf("001B")) }

        val sync = manager.createSyncUp(QueueSyncUpTarget(), SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        val result = waitTerminal(callbacks, sync.id)

        assertEquals(SyncState.Status.DONE, result.status)
        assertEquals(listOf("PATCH Account/001A"), client.requestLines())
        assertEquals(0, queueEntries().length())
    }

    // endregion

    // region Edit during a multi-page sync down (round 3) and failed writes

    @Test
    fun test_givenRecordEditedAfterStartBeforeItsPageSaved_whenSyncDownLeaveIfChanged_thenEditAndEntryKept() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        servePages(listOf(serverRecord("001A", "server-a")), listOf(serverRecord("001B", "server-b"))) {
            // Page 2 is requested: the app edits a record of that page before it is saved
            manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        }

        val sync = runSyncDown(MergeMode.LEAVE_IF_CHANGED)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("server-a", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
        assertEquals("local-b", findRecord(ACCOUNTS, "001B")!!.getString("Name"))
        val entries = queueEntries()
        assertEquals(1, entries.length())
        assertEquals("001B", entries.getJSONObject(0).getString(SyncQueue.RECORD_ID))
    }

    @Test
    fun test_givenRecordEditedAfterStartBeforeItsPageSaved_whenSyncDownOverwrite_thenServerWinsAndEntryDropped() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        servePages(listOf(serverRecord("001A", "server-a")), listOf(serverRecord("001B", "server-b"))) {
            manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        }

        runSyncDown(MergeMode.OVERWRITE)

        assertEquals("server-b", findRecord(ACCOUNTS, "001B")!!.getString("Name"))
        assertEquals(0, queueEntries().length())
    }

    @Test
    fun test_givenChildEditedAfterStartBeforeTreesSaved_whenParentChildrenLeaveIfChanged_thenWholeTreeAndEntryKept() {
        insertCleanRecord(ACCOUNTS, "001P")
        insertCleanRecord(ACCOUNTS, "001Q")
        insertCleanRecord(CONTACTS, "003C")
        val tree1 = tree("001Q", "server-q", serverRecord("003Z", "server-z", "Contact"))
        val tree2 = tree("001P", "server-p", serverRecord("003C", "server-c", "Contact"))
        servePages(listOf(tree1), listOf(tree2)) {
            manager.updateLocal(CONTACTS, "003C", JSONObject().put("Name", "local-child").put("AccountId", "001P"))
        }

        val sync = runParentChildrenSyncDown(MergeMode.LEAVE_IF_CHANGED)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("server-q", findRecord(ACCOUNTS, "001Q")!!.getString("Name"))
        assertEquals("name-001P", findRecord(ACCOUNTS, "001P")!!.getString("Name"))
        assertEquals("local-child", findRecord(CONTACTS, "003C")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenParentEditedAfterStartBeforeTreesSaved_whenParentChildrenLeaveIfChanged_thenChildrenNotSavedEither() {
        insertCleanRecord(ACCOUNTS, "001P")
        insertCleanRecord(ACCOUNTS, "001Q")
        insertCleanRecord(CONTACTS, "003C")
        val tree1 = tree("001Q", "server-q", serverRecord("003Z", "server-z", "Contact"))
        val tree2 = tree("001P", "server-p", serverRecord("003C", "server-c", "Contact"))
        servePages(listOf(tree1), listOf(tree2)) {
            manager.updateLocal(ACCOUNTS, "001P", JSONObject().put("Name", "local-p"))
        }

        runParentChildrenSyncDown(MergeMode.LEAVE_IF_CHANGED)

        assertEquals("local-p", findRecord(ACCOUNTS, "001P")!!.getString("Name"))
        assertEquals("name-003C", findRecord(CONTACTS, "003C")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenBriefcaseAndRecordDirtyAtSaveTime_whenSaveLeaveIfChanged_thenRecordAndEntryKept() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(CONTACTS, "003C")
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("Name", "local-c"))
        val target = BriefcaseSyncDownTarget(
            listOf(
                BriefcaseObjectInfo(ACCOUNTS, "Account", listOf("Id", "Name")),
                BriefcaseObjectInfo(CONTACTS, "Contact", listOf("Id", "Name"))
            )
        )
        val page = JSONArray().put(serverRecord("001A", "s")).put(serverRecord("003C", "sc", "Contact"))

        target.saveRecordsToLocalStore(manager, ACCOUNTS, page, 1L, MergeMode.LEAVE_IF_CHANGED)

        assertEquals("s", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
        assertEquals("local-c", findRecord(CONTACTS, "003C")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenWriteNotDone_whenSaveRecords_thenSyncFailsAndNothingCommitted() {
        insertCleanRecord(ACCOUNTS, "001A")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "local-a"))
        val bad = serverRecord("001A", "server-a").put(SmartStore.SOUP_ENTRY_ID, 987654L) // no such row: update returns null

        val failure = runCatching {
            SoqlSyncDownTarget("SELECT Id FROM Account").saveRecordsToLocalStore(manager, ACCOUNTS, JSONArray().put(bad), 1L)
        }.exceptionOrNull()

        assertTrue(failure is SmartStore.SmartStoreException)
        assertEquals("local-a", findRecord(ACCOUNTS, "001A")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    // endregion

    // region Helpers

    private fun tree(id: String, name: String, child: JSONObject) =
        serverRecord(id, name).put("Contacts", JSONObject().put("totalSize", 1).put("done", true).put("records", JSONArray().put(child)))

    /** Serves page 1 then page 2 (nextRecordsUrl); [onSecondPageRequested] runs when page 2 is requested, before it is saved. */
    private fun servePages(page1: List<JSONObject>, page2: List<JSONObject>, onSecondPageRequested: () -> Unit) {
        client.responder = {
            if (it.method.name != "GET") null
            else if (it.path.contains("/next-page")) {
                onSecondPageRequested()
                Reply(200, JSONObject().put("totalSize", 2).put("done", true).put("records", JSONArray(page2)).toString())
            } else {
                Reply(200, JSONObject().put("totalSize", 2).put("done", false).put("nextRecordsUrl", "/services/data/next-page").put("records", JSONArray(page1)).toString())
            }
        }
    }

    private fun runParentChildrenSyncDown(mergeMode: MergeMode): SyncState {
        val target = ParentChildrenSyncDownTarget(
            ParentInfo("Account", ACCOUNTS),
            listOf("Id", "Name"),
            "",
            ChildrenInfo("Contact", "Contacts", CONTACTS, "AccountId"),
            listOf("Id", "Name"),
            ParentChildrenSyncTargetHelper.RelationshipType.LOOKUP
        )
        val sync = manager.createSyncDown(target, SyncOptions.optionsForSyncDown(mergeMode), ACCOUNTS, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        return waitTerminal(callbacks, sync.id)
    }

    // region round 21

    private fun keyed(soup: String) {
        registerSoupWith(soup, IndexSpec("ExtId__c", SmartStore.Type.string))
        cleanRow(soup, "001A") { put("ExtId__c", "A") }
        cleanRow(soup, "001B") { put("ExtId__c", "B") }
    }

    private fun extTarget() = SoqlSyncDownTarget("ExtId__c", "LastModifiedDate", "SELECT ExtId__c FROM Account")

    private fun movedKey(soup: String, rowB: Long? = null) = JSONObject().put("Id", "001B").put("ExtId__c", "A").put("Name", "server")
        .put("LastModifiedDate", "2026-01-01T00:00:00.000+0000").put("attributes", JSONObject().put("type", "Account"))
        .also { if (rowB != null) it.put(SmartStore.SOUP_ENTRY_ID, rowB) }

    private fun rowsWithKey(soup: String, key: String) = store.query(QuerySpec.buildExactQuerySpec(soup, "ExtId__c", key, null, null, 10), 0)

    @Test
    fun test_givenIntegerIndexedLocalFlag_whenLeaveIfChangedSaveOfEditedRecord_thenEditAndEntryKept() {
        store.registerSoup("intlocal", arrayOf(IndexSpec("Id", SmartStore.Type.string), IndexSpec(SyncTarget.LOCAL, SmartStore.Type.integer)))
        cleanRow("intlocal", "001A") {}
        manager.updateLocal("intlocal", "001A", JSONObject().put("Name", "local"))

        SoqlSyncDownTarget("SELECT Id FROM Account").saveRecordsToLocalStore(manager, "intlocal", JSONArray().put(serverRecord("001A", "server")), 1L, MergeMode.LEAVE_IF_CHANGED)

        assertEquals("local", findRecord("intlocal", "001A")!!.getString("Name"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenCleanKeyHolderReferencedByQueuedContact_whenKeyMovesToOtherRow_thenKeyMovedAndRecordSaved() {
        keyed("ext3")
        insertCleanRecord(CONTACTS, "003C")
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "001A"))

        extTarget().saveRecordsToLocalStore(manager, "ext3", JSONArray().put(movedKey("ext3")), 1L)

        val rows = rowsWithKey("ext3", "A")
        assertEquals(1, rows.length())
        assertEquals("001B", rows.getJSONObject(0).getString("Id"))
        assertEquals("server", rows.getJSONObject(0).getString("Name"))
    }

    @Test
    fun test_givenPayloadCarriesOwnSoupEntryIdAndKeyHeldByCleanRow_whenOverwriteSave_thenNoDuplicateKey() {
        keyed("ext3")
        val rowB = store.query(QuerySpec.buildExactQuerySpec("ext3", "Id", "001B", null, null, 10), 0).getJSONObject(0).getLong(SmartStore.SOUP_ENTRY_ID)

        extTarget().saveRecordsToLocalStore(manager, "ext3", JSONArray().put(movedKey("ext3", rowB)), 1L)

        val rows = rowsWithKey("ext3", "A")
        assertEquals(1, rows.length())
        assertEquals("001B", rows.getJSONObject(0).getString("Id"))
    }

    @Test
    fun test_givenPayloadCarriesOwnSoupEntryIdAndKeyHeldByDirtyRow_whenOverwriteSave_thenRecordSkipped() {
        keyed("ext3")
        manager.updateLocal("ext3", "001A", JSONObject().put("Name", "local-a"))
        val rowB = store.query(QuerySpec.buildExactQuerySpec("ext3", "Id", "001B", null, null, 10), 0).getJSONObject(0).getLong(SmartStore.SOUP_ENTRY_ID)

        extTarget().saveRecordsToLocalStore(manager, "ext3", JSONArray().put(movedKey("ext3", rowB)), 1L)

        assertEquals("001A", rowsWithKey("ext3", "A").getJSONObject(0).getString("Id"))
        assertEquals(1, rowsWithKey("ext3", "A").length())
        assertEquals("B", findRecord("ext3", "001B")!!.getString("ExtId__c"))
        assertEquals(1, queueEntries().length())
    }

    @Test
    fun test_givenRecordSkippedForDirtyKeyHolder_whenSyncDown_thenMaxTimeStampStaysBelowIt() {
        keyed("ext3")
        manager.updateLocal("ext3", "001A", JSONObject().put("Name", "local-a"))
        serve(movedKey("ext3"))
        val sync = manager.createSyncDown(extTarget(), SyncOptions.optionsForSyncDown(MergeMode.OVERWRITE), "ext3", null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)

        val result = waitTerminal(callbacks, sync.id)

        assertEquals(SyncState.Status.DONE, result.status)
        val stamp = com.salesforce.androidsdk.mobilesync.util.Constants.TIMESTAMP_FORMAT.parse("2026-01-01T00:00:00.000+0000")!!.time
        assertTrue("maxTimeStamp ${result.maxTimeStamp}", result.maxTimeStamp < stamp)
    }

    // endregion

    private fun serve(vararg records: JSONObject) {
        val page = JSONObject().put("totalSize", records.size).put("done", true).put("records", JSONArray(records.toList()))
        client.responder = { if (it.method.name == "GET") Reply(200, page.toString()) else null }
    }

    private fun serverRecord(id: String, name: String, type: String = "Account") = JSONObject()
        .put("Id", id)
        .put("Name", name)
        .put("LastModifiedDate", "2026-01-01T00:00:00.000+0000")
        .put("attributes", JSONObject().put("type", type))

    private fun runSyncDown(mergeMode: MergeMode): SyncState {
        val target: SyncDownTarget = SoqlSyncDownTarget("SELECT Id, Name FROM Account")
        val sync = manager.createSyncDown(target, SyncOptions.optionsForSyncDown(mergeMode), ACCOUNTS, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        return waitTerminal(callbacks, sync.id)
    }

    private fun waitTerminal(callbacks: SyncUpdateCallbackQueue, id: Long): SyncState {
        while (true) {
            val state = callbacks.getNextSyncUpdate(id)
            if (state.status != SyncState.Status.RUNNING && state.status != SyncState.Status.NEW) return state
        }
    }

    private fun findRecord(soupName: String, id: String): JSONObject? =
        store.query(QuerySpec.buildExactQuerySpec(soupName, "Id", id, null, null, 10), 0).optJSONObject(0)

    private fun queueEntries(): JSONArray = store.query(
        QuerySpec.buildAllQuerySpec(SyncQueue.QUEUE_SOUP, SyncQueue.SEQUENCE, QuerySpec.Order.ascending, 1000),
        0
    )

    private fun insertCleanRecord(soup: String, id: String) {
        store.create(
            soup,
            JSONObject()
                .put("Id", id)
                .put("Name", "name-$id")
                .put("attributes", JSONObject().put("type", "Account"))
                .put(SyncTarget.LOCAL, false)
                .put(SyncTarget.LOCALLY_CREATED, false)
                .put(SyncTarget.LOCALLY_UPDATED, false)
                .put(SyncTarget.LOCALLY_DELETED, false)
        )
    }

    private fun registerRecordSoup(name: String) {
        store.registerSoup(
            name,
            arrayOf(
                IndexSpec("Id", SmartStore.Type.string),
                IndexSpec("Name", SmartStore.Type.string),
                IndexSpec("AccountId", SmartStore.Type.string),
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

    companion object {
        private const val DB_NAME = "queueSyncDownConsistencyTestDb"
        private const val ACCOUNTS = "accounts"
        private const val CONTACTS = "contacts"
    }

    // endregion
}
