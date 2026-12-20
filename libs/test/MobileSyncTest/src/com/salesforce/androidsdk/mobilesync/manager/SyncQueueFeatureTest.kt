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
import com.salesforce.androidsdk.mobilesync.app.Features
import com.salesforce.androidsdk.mobilesync.app.MobileSyncSDKManager
import com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest.FakeRestClient
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.target.SyncUpTarget
import com.salesforce.androidsdk.mobilesync.util.SyncOptions
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.mobilesync.util.SyncUpdateCallbackQueue
import com.salesforce.androidsdk.smartstore.store.IndexSpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tests of the app feature code reported when the app uses the sync-up change queue.
 * With no user, the feature is registered globally.
 */
@RunWith(AndroidJUnit4::class)
class SyncQueueFeatureTest {

    private lateinit var store: SmartStore
    private lateinit var manager: SyncManager

    @Before
    fun setUp() {
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
        store = MobileSyncSDKManager.getInstance().getGlobalSmartStore(DB_NAME)
        manager = SyncManager.getInstance(null, null, store)
        manager.restClient = FakeRestClient()
        store.registerSoup(
            SOUP,
            arrayOf(
                IndexSpec("Id", SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string),
            )
        )
        MobileSyncSDKManager.getInstance().unregisterUsedAppFeature(Features.FEATURE_SYNC_QUEUE)
    }

    @After
    fun tearDown() {
        MobileSyncSDKManager.getInstance().unregisterUsedAppFeature(Features.FEATURE_SYNC_QUEUE)
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
    }

    @Test
    fun test_givenNoQueueUse_thenFeatureIsNotRegistered() {
        assertFalse(isRegistered())
    }

    @Test
    fun test_whenCreateLocal_thenFeatureIsRegistered() {
        manager.createLocal(SOUP, account("local_1"))
        assertTrue(isRegistered())
    }

    @Test
    fun test_whenUpdateLocal_thenFeatureIsRegistered() {
        store.upsert(
            SOUP,
            account("001000000000001").put(SyncTarget.LOCAL, false),
            "Id",
            false
        )
        manager.updateLocal(SOUP, "001000000000001", JSONObject().put("Name", "new"))
        assertTrue(isRegistered())
    }

    @Test
    fun test_whenDeleteLocal_thenFeatureIsRegistered() {
        store.upsert(
            SOUP,
            account("001000000000001").put(SyncTarget.LOCAL, false),
            "Id",
            false
        )
        manager.deleteLocal(SOUP, "001000000000001")
        assertTrue(isRegistered())
    }

    @Test
    fun test_whenQueueSyncUpRuns_thenFeatureIsRegistered() {
        runSyncUp(QueueSyncUpTarget() as SyncUpTarget, SyncQueue.QUEUE_SOUP)
        assertTrue(isRegistered())
    }

    @Test
    fun test_whenFlagBasedSyncUpRuns_thenFeatureIsNotRegistered() {
        runSyncUp(SyncUpTarget(), SOUP)
        assertFalse(isRegistered())
    }

    private fun isRegistered() =
        MobileSyncSDKManager.getInstance().isGlobalFeatureRegistered(Features.FEATURE_SYNC_QUEUE)

    private fun runSyncUp(target: SyncUpTarget, soupName: String) {
        val sync = manager.createSyncUp(target, SyncOptions.optionsForSyncUp(emptyList()), soupName, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        while (true) {
            val state = callbacks.getNextSyncUpdate(sync.id)
            if (state.status != SyncState.Status.RUNNING && state.status != SyncState.Status.NEW) return
        }
    }

    private fun account(id: String) = JSONObject()
        .put("Id", id)
        .put("Name", "name-$id")
        .put("attributes", JSONObject().put("type", "Account"))

    companion object {
        private const val DB_NAME = "sync_queue_feature_test_db"
        private const val SOUP = "sqFeatureAccounts"
    }
}
