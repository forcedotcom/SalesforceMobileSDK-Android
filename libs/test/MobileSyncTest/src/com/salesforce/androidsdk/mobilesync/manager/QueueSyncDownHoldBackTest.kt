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
import com.salesforce.androidsdk.mobilesync.target.RefreshSyncDownTarget
import com.salesforce.androidsdk.mobilesync.target.SoqlSyncDownTarget
import com.salesforce.androidsdk.mobilesync.target.SyncDownTarget
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.util.BriefcaseObjectInfo
import com.salesforce.androidsdk.mobilesync.util.ChildrenInfo
import com.salesforce.androidsdk.mobilesync.util.Constants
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URLDecoder
import java.util.Date

/**
 * Tests of the time stamp hold-back of sync down: under LEAVE_IF_CHANGED the stored `maxTimeStamp` stays below the oldest
 * record (tree) the sync left alone, so that a reSync fetches it again once it is no longer dirty.
 * Network-free: the fake server applies the `reSync` cutoff of the queries it receives.
 */
@RunWith(AndroidJUnit4::class)
class QueueSyncDownHoldBackTest {

    private lateinit var store: SmartStore
    private lateinit var manager: SyncManager
    private lateinit var client: FakeRestClient

    /** A server record: id, name and modification time (null: no date at all) */
    private class Rec(val id: String, val name: String, val ms: Long?)

    private var cutoffs = emptyList<List<Long>>() // the cutoffs found in each query received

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
        cutoffs = emptyList()
    }

    @After
    fun tearDown() {
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
    }

    // region Default (SOQL) targets

    @Test
    fun test_givenDirtyRecordAmongThree_whenSyncDown_thenTimeStampHeldBelowItAndNextRunFetchesItOnceClean() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3)))

        val sync = runSyncDown(SOQL_SORTED, MergeMode.LEAVE_IF_CHANGED)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(T2 - 1, stored(sync))
        assertEquals("a", name("001A"))
        assertEquals("local-b", name("001B"))
        assertEquals("c", name("001C"))

        cleanRecord(ACCOUNTS, "001B")
        val resync = runResync(sync)

        assertEquals(listOf(T2 - 1), cutoffs.last())
        assertEquals("b", name("001B"))
        assertEquals(T3, stored(resync))
    }

    @Test
    fun test_givenNoDirtyRecordOrOverwrite_whenSyncDown_thenTimeStampIsThePageMaximum() {
        insertCleanRecord(ACCOUNTS, "001B")
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3)))
        assertEquals(T3, stored(runSyncDown(SOQL_SORTED, MergeMode.LEAVE_IF_CHANGED)))

        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        val overwrite = runSyncDown(SOQL_SORTED, MergeMode.OVERWRITE)

        assertEquals(T3, stored(overwrite))
        assertEquals("b", name("001B"))
    }

    @Test
    fun test_givenSkippedRecordOnFirstPageOnly_whenSyncDown_thenCapPersistsAcrossPages() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        val created = manager.createSyncDown(SoqlSyncDownTarget(SOQL_SORTED), SyncOptions.optionsForSyncDown(MergeMode.LEAVE_IF_CHANGED), ACCOUNTS, null)
        var persistedAfterPageOne: Long? = null
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3), Rec("001D", "d", T4)), pageSize = 2) { page ->
            if (page == 1) persistedAfterPageOne = stored(created)
        }

        val sync = runCreated(created)

        // Sorted target: the checkpoint is persisted page by page, already held below the skipped record after page one
        assertEquals(T2 - 1, persistedAfterPageOne)
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(T2 - 1, stored(sync))
        assertEquals("d", name("001D"))
    }

    @Test
    fun test_givenSortedRunWhosePageTwoSkipsRecordWithStampOfPageOne_whenSyncDown_thenStoredValueDropsToItButNotBelowRunStart() {
        insertCleanRecord(ACCOUNTS, "001C")
        manager.updateLocal(ACCOUNTS, "001C", JSONObject().put("Name", "local-c"))
        var persistedAfterPageOne: Long? = null
        val sync = manager.createSyncDown(SoqlSyncDownTarget(SOQL_SORTED), SyncOptions.optionsForSyncDown(MergeMode.LEAVE_IF_CHANGED), ACCOUNTS, null)
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T2), Rec("001D", "d", T3)), pageSize = 2) { page ->
            if (page == 1) persistedAfterPageOne = manager.getSyncStatus(sync.id)!!.maxTimeStamp
        }
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        val done = waitTerminal(callbacks, sync.id)

        assertEquals(T2, persistedAfterPageOne)
        assertEquals(T2 - 1, stored(done))
    }

    @Test
    fun test_givenUnsortedTarget_whenSyncDownSkipsRecord_thenCappedAtEndOfRun() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        val created = manager.createSyncDown(SoqlSyncDownTarget(SOQL_UNSORTED), SyncOptions.optionsForSyncDown(MergeMode.LEAVE_IF_CHANGED), ACCOUNTS, null)
        val startValue = stored(created)
        var persistedAfterPageOne: Long? = null
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3)), pageSize = 2) { page ->
            if (page == 1) persistedAfterPageOne = stored(created)
        }

        val sync = runCreated(created)

        // Unsorted target: nothing is persisted before the end of the run
        assertEquals(startValue, persistedAfterPageOne)
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(T2 - 1, stored(sync))
        assertEquals("c", name("001C"))
    }

    @Test
    fun test_givenGetIdsToSkipOverride_whenSyncDown_thenRecordLeftAloneByTheAppHoldsTheTimeStamp() {
        insertCleanRecord(ACCOUNTS, "001B")
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3)))
        val target = object : SoqlSyncDownTarget(SOQL_SORTED) {
            override fun getIdsToSkip(syncManager: SyncManager, soupName: String): Set<String> = setOf("001B")
        }

        val sync = runTask(target, MergeMode.LEAVE_IF_CHANGED, start = -1)

        assertEquals(T2 - 1, sync.maxTimeStamp)
        assertEquals("name-001B", name("001B"))
    }

    @Test
    fun test_givenCustomSaverThatConsumesTheArray_whenSyncDown_thenOnlyTheRecordsTheSdkSkippedHoldTheTimeStamp() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3)))
        val target = object : SoqlSyncDownTarget(SOQL_SORTED) {
            override fun saveRecordsToLocalStore(syncManager: SyncManager, soupName: String, records: JSONArray, syncId: Long) {
                super.saveRecordsToLocalStore(syncManager, soupName, records, syncId)
                while (records.length() > 0) records.remove(0) // the app's saver empties the array it was given
            }
        }

        val sync = runTask(target, MergeMode.LEAVE_IF_CHANGED, start = -1)

        // The records the saver consumed (A) are not mistaken for skipped ones: only B holds the time stamp
        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(T2 - 1, sync.maxTimeStamp)
        assertEquals("a", name("001A"))
        assertEquals("c", name("001C"))
        assertEquals("local-b", name("001B"))
    }

    @Test
    fun test_givenSkippedRecordWithoutDate_whenSyncDown_thenTimeStampStaysAtRunStart() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", null), Rec("001C", "c", T3)), applyCutoff = false)
        // the app computes the stamp of a page itself (it ignores the record without a date)
        val target = object : SoqlSyncDownTarget(SOQL_SORTED) {
            override fun getLatestModificationTimeStamp(records: JSONArray): Long =
                if (records.length() > 1) T3 else super.getLatestModificationTimeStamp(records)
        }

        val sync = runTask(target, MergeMode.LEAVE_IF_CHANGED, start = T1 - 500)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("a", name("001A"))
        assertEquals("c", name("001C"))
        assertEquals("local-b", name("001B"))
        assertEquals(T1 - 500, sync.maxTimeStamp)
    }

    @Test
    fun test_givenSkippedRecordOlderThanRunStart_whenSyncDown_thenTimeStampNeverGoesBelowRunStart() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3)), applyCutoff = false)
        val target = object : SoqlSyncDownTarget(SOQL_SORTED) {
            // the fake server ignores the cutoff of this run: B is older than where the run started
            override fun getLatestModificationTimeStamp(records: JSONArray): Long =
                if (records.length() > 1) T3 else super.getLatestModificationTimeStamp(records)
        }

        val sync = runTask(target, MergeMode.LEAVE_IF_CHANGED, start = T2 + 500)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("a", name("001A"))
        assertEquals("c", name("001C"))
        assertEquals("local-b", name("001B"))
        assertEquals(T2 + 500, sync.maxTimeStamp)
    }

    @Test
    fun test_givenHeldRun_whenReSyncOrReSyncAfterStop_thenStartsFromHeldValueWithoutCarryingState() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3)))
        val sync = runSyncDown(SOQL_SORTED, MergeMode.LEAVE_IF_CHANGED)
        assertEquals(T2 - 1, stored(sync))

        // B is still dirty: held again at the same value
        val second = runResync(sync)
        assertEquals(listOf(T2 - 1), cutoffs.last())
        assertEquals(T2 - 1, stored(second))

        // Stopped run: reSync subtracts 1 ms from the stored value
        val stopped = manager.getSyncStatus(sync.id)!!
        stopped.status = SyncState.Status.STOPPED
        stopped.save(store)
        val third = runResync(stopped)
        assertEquals(listOf(T2 - 2), cutoffs.last())
        assertEquals(T2 - 1, stored(third))

        // B is clean: a new run does not carry the old hold-back
        cleanRecord(ACCOUNTS, "001B")
        val fourth = runResync(third)
        assertEquals(listOf(T2 - 1), cutoffs.last())
        assertEquals(T3, stored(fourth))
    }

    @Test
    fun test_givenSortedRunStoppedAtPageTwoAfterPageOneSkipped_whenReSync_thenCutoffIsStoppedCheckpointMinusOneMs() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        val created = manager.createSyncDown(SoqlSyncDownTarget(SOQL_SORTED), SyncOptions.optionsForSyncDown(MergeMode.LEAVE_IF_CHANGED), ACCOUNTS, null)
        var stopAsked = false
        serveAccounts(listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3), Rec("001D", "d", T4)), pageSize = 2) { page ->
            if (page == 1 && !stopAsked) { // the first run is asked to stop as it requests page two
                stopAsked = true
                manager.stop()
            }
        }

        val stopped = runCreated(created)

        assertEquals(SyncState.Status.STOPPED, stopped.status)
        assertEquals(T2 - 1, stored(stopped)) // persisted checkpoint: held below the skipped record of page one
        assertEquals("a", name("001A"))
        assertEquals(null, name("001C")) // page two was not saved

        manager.restart(false, null)
        cleanRecord(ACCOUNTS, "001B")
        val resync = runResync(stopped)

        assertEquals(listOf(T2 - 2), cutoffs.last()) // reSync after a stop subtracts 1 ms from the stored value
        assertEquals(SyncState.Status.DONE, resync.status)
        assertEquals("b", name("001B"))
        assertEquals("d", name("001D"))
        assertEquals(T4, stored(resync))
    }

    // endregion

    // region Parent-children

    @Test
    fun test_givenTreeWithDirtyChild_whenSyncDown_thenHeldAtParentAndReSyncFetchesWholeTree() {
        insertCleanRecord(CONTACTS, "003B")
        manager.updateLocal(CONTACTS, "003B", JSONObject().put("Name", "local-child"))
        val trees = listOf(
            Tree("001P1", T1, listOf("003A" to T1 + 20, "003B" to T1 + 100)),
            Tree("001P2", T3, listOf("003C" to T3 + 10))
        )
        servePc(trees)

        val sync = runSyncDown(pcTarget(), MergeMode.LEAVE_IF_CHANGED)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(T1 - 1, stored(sync))
        assertEquals("server-003C", name("003C", CONTACTS)) // the other tree was saved
        assertEquals("local-child", name("003B", CONTACTS))

        cleanRecord(CONTACTS, "003B")
        val resync = runResync(sync)

        assertEquals(listOf(T1 - 1, T1 - 1), cutoffs.last())
        assertEquals("server-003A", name("003A", CONTACTS))
        assertEquals("server-003B", name("003B", CONTACTS))
        assertEquals(T3 + 10, stored(resync))
    }

    @Test
    fun test_givenSkippedTreeWithChildOlderThanParent_whenSyncDown_thenHeldAtEarliestMember() {
        insertCleanRecord(CONTACTS, "003B")
        manager.updateLocal(CONTACTS, "003B", JSONObject().put("Name", "local-child"))
        servePc(listOf(Tree("001P1", T2, listOf("003A" to T1, "003B" to T3))))

        val sync = runSyncDown(pcTarget(), MergeMode.LEAVE_IF_CHANGED)

        assertEquals(T1 - 1, stored(sync))
    }

    // endregion

    // region Briefcase and Refresh

    @Test
    fun test_givenBriefcaseWithDirtyRecord_whenSyncDown_thenHeldAtItsTargetLevelModificationDate() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        // The per-object field (SystemModstamp) is dated differently from the target-level LastModifiedDate: the hold-back
        // must come from the target-level one (the one the checkpoint of the target is made of)
        fun withStamp(r: JSONObject, ms: Long) = r.put("SystemModstamp", iso(ms))
        val page = JSONArray().put(withStamp(account("001A", "a", T1), T3 + 900)).put(withStamp(account("001B", "b", T2), T1 + 300))
            .put(withStamp(account("001C", "c", T3), T4 + 900))
        val target = object : BriefcaseSyncDownTarget(
            listOf(BriefcaseObjectInfo(ACCOUNTS, "Account", listOf("Id", "Name"), null, "SystemModstamp"))
        ) {
            override fun startFetch(syncManager: SyncManager, maxTimeStamp: Long): JSONArray = page
            override fun continueFetch(syncManager: SyncManager): JSONArray? = null
        }

        val sync = runTask(target, MergeMode.LEAVE_IF_CHANGED, start = -1)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(T2 - 1, sync.maxTimeStamp)
        assertEquals("local-b", name("001B"))
        assertEquals("a", name("001A"))
        assertEquals("c", name("001C"))
    }

    @Test
    fun test_givenBriefcaseSkippedRecordWithoutModificationField_whenSyncDown_thenHeldAtRunStart() {
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        val page = JSONArray().put(account("001A", "a", T1)).put(account("001B", "b", null)).put(account("001C", "c", T3))
        val target = object : BriefcaseSyncDownTarget(listOf(BriefcaseObjectInfo(ACCOUNTS, "Account", listOf("Id", "Name")))) {
            override fun startFetch(syncManager: SyncManager, maxTimeStamp: Long): JSONArray = page
            override fun continueFetch(syncManager: SyncManager): JSONArray? = null
            override fun getLatestModificationTimeStamp(records: JSONArray): Long =
                if (records.length() > 1) T3 else super.getLatestModificationTimeStamp(records) // the page itself is dated
        }

        val sync = runTask(target, MergeMode.LEAVE_IF_CHANGED, start = T1 - 500)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("a", name("001A"))
        assertEquals("c", name("001C"))
        assertEquals("local-b", name("001B"))
        assertEquals(T1 - 500, sync.maxTimeStamp)
    }

    @Test
    fun test_givenRefreshTargetWithDirtyRecord_whenSyncDown_thenRecordSkippedButCheckpointIsTheNormalOne() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("Name", "local-b"))
        val records = listOf(Rec("001A", "a", T1), Rec("001B", "b", T2), Rec("001C", "c", T3))
        client.responder = {
            val page = JSONObject().put("totalSize", 2).put("done", true)
                .put("records", JSONArray(records.filter { r -> URLDecoder.decode(it.path, "UTF-8").contains("'${r.id}'") }.map { r -> accountJson(r) }))
            Reply(200, page.toString())
        }
        insertCleanRecord(ACCOUNTS, "001C")
        val target = RefreshSyncDownTarget(listOf("Id", "Name", "LastModifiedDate"), "Account", ACCOUNTS)

        val sync = runTask(target, MergeMode.LEAVE_IF_CHANGED, start = -1)

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals("local-b", name("001B"))
        assertEquals("c", name("001C"))
        assertEquals(T3, sync.maxTimeStamp)
    }

    // endregion

    // region Helpers

    private class Tree(val id: String, val ms: Long, val children: List<Pair<String, Long>>)

    private fun pcTarget() = ParentChildrenSyncDownTarget(
        ParentInfo("Account", ACCOUNTS),
        listOf("Id", "Name"),
        "",
        ChildrenInfo("Contact", "Contacts", CONTACTS, "AccountId"),
        listOf("Id", "Name"),
        ParentChildrenSyncTargetHelper.RelationshipType.LOOKUP
    )

    /** Serves the trees ordered by parent date; applies the cutoff (children first in the query, then parent) */
    private fun servePc(trees: List<Tree>) {
        client.responder = { req ->
            if (req.method.name != "GET") null
            else {
                val found = cutoffsOf(req.path)
                cutoffs = cutoffs + listOf(found)
                val childCut = found.firstOrNull()
                val parentCut = found.lastOrNull()
                val records = trees.filter { parentCut == null || it.ms > parentCut }.map { t ->
                    val children = JSONArray(t.children.filter { childCut == null || it.second > childCut }.map { (id, ms) ->
                        JSONObject().put("Id", id).put("Name", "server-$id").put("AccountId", t.id)
                            .put("LastModifiedDate", iso(ms)).put("attributes", JSONObject().put("type", "Contact"))
                    })
                    JSONObject().put("Id", t.id).put("Name", "server-${t.id}").put("LastModifiedDate", iso(t.ms))
                        .put("attributes", JSONObject().put("type", "Account"))
                        .put("Contacts", JSONObject().put("totalSize", children.length()).put("done", true).put("records", children))
                }
                Reply(200, JSONObject().put("totalSize", records.size).put("done", true).put("records", JSONArray(records)).toString())
            }
        }
    }

    /** Serves the records (in the given order) that pass the cutoff of the query, [pageSize] at a time; [onPage] sees each page request */
    private fun serveAccounts(records: List<Rec>, pageSize: Int = 100, applyCutoff: Boolean = true, onPage: (Int) -> Unit = {}) {
        var cutoff: Long? = null
        fun page(n: Int, passing: List<Rec>): Reply {
            onPage(n)
            val slice = passing.drop(n * pageSize).take(pageSize)
            val more = (n + 1) * pageSize < passing.size
            val json = JSONObject().put("totalSize", passing.size).put("done", !more)
                .put("records", JSONArray(slice.map { accountJson(it) }))
            if (more) json.put("nextRecordsUrl", "/services/data/next-page-${n + 1}")
            return Reply(200, json.toString())
        }
        client.responder = { req ->
            if (req.method.name != "GET") null
            else {
                val decoded = URLDecoder.decode(req.path, "UTF-8")
                val next = Regex("next-page-(\\d+)").find(decoded)
                if (next == null) {
                    val found = cutoffsOf(req.path)
                    cutoffs = cutoffs + listOf(found)
                    cutoff = if (applyCutoff) found.lastOrNull() else null
                }
                val passing = records.filter { cutoff == null || (it.ms ?: 0) > cutoff!! }
                page(next?.groupValues?.get(1)?.toInt() ?: 0, passing)
            }
        }
    }

    private fun cutoffsOf(path: String): List<Long> =
        Regex("""LastModifiedDate\s*>\s*(\d{4}-\d{2}-\d{2}T[\d:.]+[+\- ]\d{4})""")
            .findAll(URLDecoder.decode(path, "UTF-8"))
            .map { Constants.TIMESTAMP_FORMAT.parse(it.groupValues[1].replace(' ', '+'))!!.time }.toList()

    private fun iso(ms: Long): String = Constants.TIMESTAMP_FORMAT.format(Date(ms))

    private fun accountJson(r: Rec): JSONObject = JSONObject().put("Id", r.id).put("Name", r.name)
        .put("attributes", JSONObject().put("type", "Account")).also { json -> r.ms?.let { json.put("LastModifiedDate", iso(it)) } }

    private fun account(id: String, name: String, ms: Long?) = accountJson(Rec(id, name, ms))

    private fun briefcase(page: JSONArray): BriefcaseSyncDownTarget =
        object : BriefcaseSyncDownTarget(listOf(BriefcaseObjectInfo(ACCOUNTS, "Account", listOf("Id", "Name")))) {
            override fun startFetch(syncManager: SyncManager, maxTimeStamp: Long): JSONArray = page
            override fun continueFetch(syncManager: SyncManager): JSONArray? = null
        }

    /** Runs the task on the target object itself (a stub subclass would be lost by a reload from JSON) */
    private fun runTask(target: SyncDownTarget, mergeMode: MergeMode, start: Long): SyncState {
        val options = SyncOptions.optionsForSyncDown(mergeMode)
        val saved = manager.createSyncDown(target, options, ACCOUNTS, null)
        val sync = SyncState(saved.id, SyncState.Type.syncDown, null, target, options, ACCOUNTS)
        sync.maxTimeStamp = start
        SyncDownTask(manager, sync, null).run()
        return sync
    }

    private fun runSyncDown(target: SyncDownTarget, mergeMode: MergeMode): SyncState {
        val sync = manager.createSyncDown(target, SyncOptions.optionsForSyncDown(mergeMode), ACCOUNTS, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        return waitTerminal(callbacks, sync.id)
    }

    private fun runCreated(sync: SyncState): SyncState {
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        return waitTerminal(callbacks, sync.id)
    }

    private fun runSyncDown(query: String, mergeMode: MergeMode) = runSyncDown(SoqlSyncDownTarget(query), mergeMode)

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

    /** The value persisted for the sync */
    private fun stored(sync: SyncState): Long = manager.getSyncStatus(sync.id)!!.maxTimeStamp

    private fun name(id: String, soup: String = ACCOUNTS): String? = findRecord(soup, id)?.optString("Name")

    private fun findRecord(soupName: String, id: String): JSONObject? =
        store.query(QuerySpec.buildExactQuerySpec(soupName, "Id", id, null, null, 10), 0).optJSONObject(0)

    /** The local edit was sent: the row is clean and has no entry */
    private fun cleanRecord(soup: String, id: String) {
        val row = findRecord(soup, id)!!
        row.put(SyncTarget.LOCAL, false).put(SyncTarget.LOCALLY_UPDATED, false)
        store.update(soup, row, row.getLong(SmartStore.SOUP_ENTRY_ID))
        SyncQueue.deleteEntriesForRecord(store, soup, id)
        assertTrue(SyncQueue.findEntriesReferencing(store, id).isEmpty())
    }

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

    companion object {
        private const val DB_NAME = "queueSyncDownHoldBackTestDb"
        private const val ACCOUNTS = "accounts"
        private const val CONTACTS = "contacts"
        private const val SOQL_SORTED = "SELECT Id, Name, LastModifiedDate FROM Account"
        private const val SOQL_UNSORTED = "SELECT Id, Name, LastModifiedDate FROM Account ORDER BY Name"
        private const val BASE = 1767225600000L // 2026-01-01T00:00:00Z
        private const val T1 = BASE + 1000
        private const val T2 = BASE + 2000
        private const val T3 = BASE + 3000
        private const val T4 = BASE + 4000
    }

    // endregion
}
