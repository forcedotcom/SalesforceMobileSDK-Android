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

import android.accounts.AccountManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.salesforce.androidsdk.accounts.UserAccount
import com.salesforce.androidsdk.accounts.UserAccountBuilder
import com.salesforce.androidsdk.mobilesync.app.Features
import com.salesforce.androidsdk.mobilesync.app.MobileSyncSDKManager
import com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest.FakeRestClient
import com.salesforce.androidsdk.mobilesync.manager.SyncManager.MobileSyncException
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tests of the app feature code reported when the app uses the sync-up change queue: it is registered
 * for the user of the sync manager (else globally), never by a flag-based sync up.
 */
@RunWith(AndroidJUnit4::class)
class SyncQueueFeatureTest {

    private val sdk get() = MobileSyncSDKManager.getInstance()
    private lateinit var store: SmartStore
    private lateinit var userA: UserAccount
    private lateinit var userB: UserAccount

    @Before
    fun setUp() {
        // These suites stub single requests: batching is covered by QueueBatchedReplayTest
        QueueSyncUpTarget.defaultMaxBatchSize = 1
        removeAccounts()
        sdk.unregisterUsedAppFeature(Features.FEATURE_SYNC_QUEUE)
        SyncManager.reset()
        sdk.removeGlobalSmartStore(DB_NAME)
        store = sdk.getGlobalSmartStore(DB_NAME)
        store.registerSoup(
            SOUP,
            arrayOf(
                IndexSpec("Id", SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string),
            )
        )
    }

    @After
    fun tearDown() {
        QueueSyncUpTarget.defaultMaxBatchSize = QueueSyncUpTarget.MAX_BATCH_SIZE
        if (this::userA.isInitialized) sdk.unregisterUsedAppFeature(Features.FEATURE_SYNC_QUEUE, userA)
        if (this::userB.isInitialized) sdk.unregisterUsedAppFeature(Features.FEATURE_SYNC_QUEUE, userB)
        sdk.unregisterUsedAppFeature(Features.FEATURE_SYNC_QUEUE)
        removeAccounts()
        SyncManager.reset()
        sdk.removeGlobalSmartStore(DB_NAME)
    }

    // region No user: global

    @Test
    fun test_givenNoQueueUse_thenFeatureIsNotRegistered() {
        newManager(null)
        assertFalse(isGlobalRegistered())
    }

    @Test
    fun test_whenCreateLocal_thenFeatureIsRegistered() {
        newManager(null).createLocal(SOUP, account("local_1"))
        assertTrue(isGlobalRegistered())
    }

    @Test
    fun test_whenUpdateLocal_thenFeatureIsRegistered() {
        insertClean("001000000000001")
        newManager(null).updateLocal(SOUP, "001000000000001", JSONObject().put("Name", "new"))
        assertTrue(isGlobalRegistered())
    }

    @Test
    fun test_whenDeleteLocal_thenFeatureIsRegistered() {
        insertClean("001000000000001")
        newManager(null).deleteLocal(SOUP, "001000000000001")
        assertTrue(isGlobalRegistered())
    }

    @Test
    fun test_whenQueueSyncUpRuns_thenFeatureIsRegistered() {
        runSyncUp(newManager(null), QueueSyncUpTarget() as SyncUpTarget, SyncQueue.QUEUE_SOUP)
        assertTrue(isGlobalRegistered())
    }

    @Test
    fun test_whenFlagBasedSyncUpRuns_thenFeatureIsNotRegistered() {
        runSyncUp(newManager(null), SyncUpTarget(), SOUP)
        assertFalse(isGlobalRegistered())
    }

    @Test
    fun test_givenMissingSoup_whenLocalWrite_thenFeatureIsNotRegistered() {
        val manager = newManager(null)
        for (write in listOf<() -> Unit>(
            { manager.createLocal("missingSoup", account("local_1")) },
            { manager.updateLocal("missingSoup", "001000000000001", JSONObject().put("Name", "x")) },
            { manager.deleteLocal("missingSoup", "001000000000001") },
        )) {
            try {
                write()
                fail("Expected a MobileSyncException")
            } catch (_: MobileSyncException) {
            }
        }
        assertFalse(isGlobalRegistered())
    }

    @Test
    fun test_givenLastModifiedDateInChanges_whenUpdateLocal_thenRejectedAndFeatureIsNotRegistered() {
        insertClean("001000000000001")
        try {
            newManager(null).updateLocal(SOUP, "001000000000001", JSONObject().put("Name", "x").put("LastModifiedDate", "y"))
            fail("Expected a MobileSyncException")
        } catch (_: MobileSyncException) {
        }
        assertFalse(isGlobalRegistered())
    }

    @Test
    fun test_givenStoppedManager_whenQueueReplayWorkerStarts_thenFeatureIsNotRegistered() {
        val manager = newManager(null)
        val sync = manager.createSyncUp(
            QueueSyncUpTarget() as SyncUpTarget, SyncOptions.optionsForSyncUp(emptyList()), SyncQueue.QUEUE_SOUP, null
        )
        manager.stop()
        // The worker checks for a stop request first: the manager was stopped between runSync and the worker start
        QueueSyncUpTask(manager, sync, null).run()
        assertFalse(isGlobalRegistered())
    }

    // endregion

    // region Users

    @Test
    fun test_givenTwoAccounts_whenQueueIsUsed_thenOnlyTheManagersUserIsMarked() {
        createUsers()
        newManager(userA).createLocal(SOUP, account("local_1"))
        assertTrue(isUserRegistered(userA))
        assertFalse(isUserRegistered(userB))
        assertFalse(isGlobalRegistered())

        runSyncUp(newManager(userB), QueueSyncUpTarget() as SyncUpTarget, SyncQueue.QUEUE_SOUP)
        assertTrue(isUserRegistered(userB))
        assertFalse(isGlobalRegistered())
    }

    @Test
    fun test_givenManagerCreatedBeforeTokenRotation_whenFirstQueueUse_thenRotatedTokensArePreserved() {
        createUsers()
        val manager = newManager(userA)
        // Tokens rotate after the manager got its snapshot of the account
        val rotated = UserAccountBuilder.getInstance().populateFromUserAccount(userA)
            .authToken("rotated_auth_token").refreshToken("rotated_refresh_token").build()
        sdk.userAccountManager.updateAccount(sdk.userAccountManager.buildAccount(userA), rotated)

        manager.createLocal(SOUP, account("local_1"))

        val stored = sdk.userAccountManager.getUserFromOrgAndUserId(userA.orgId, userA.userId)!!
        assertEquals("rotated_auth_token", stored.authToken)
        assertEquals("rotated_refresh_token", stored.refreshToken)
        assertTrue(stored.featureFlags.contains(Features.FEATURE_SYNC_QUEUE))
    }

    @Test
    fun test_givenTokensRotatedAfterTheAccountLookup_whenFlagIsRegistered_thenRotatedTokensArePreserved() {
        createUsers()
        // Snapshot taken, then a token refresh lands before the flag is persisted
        val snapshot = sdk.userAccountManager.getUserFromOrgAndUserId(userA.orgId, userA.userId)!!
        val rotated = UserAccountBuilder.getInstance().populateFromUserAccount(userA)
            .authToken("rotated_auth_token").refreshToken("rotated_refresh_token").build()
        sdk.userAccountManager.updateAccount(sdk.userAccountManager.buildAccount(userA), rotated)

        sdk.registerUsedAppFeature(Features.FEATURE_SYNC_QUEUE, snapshot)

        val stored = sdk.userAccountManager.getUserFromOrgAndUserId(userA.orgId, userA.userId)!!
        assertEquals("rotated_auth_token", stored.authToken)
        assertEquals("rotated_refresh_token", stored.refreshToken)
        assertTrue(stored.featureFlags.contains(Features.FEATURE_SYNC_QUEUE))
    }

    @Test
    fun test_givenFlagPersisted_whenUnregistered_thenItIsClearedInTheStoredAccount() {
        createUsers()
        sdk.registerUsedAppFeature(Features.FEATURE_SYNC_QUEUE, userA)
        assertTrue(isUserRegistered(userA))
        sdk.unregisterUsedAppFeature(Features.FEATURE_SYNC_QUEUE, userA)
        val stored = sdk.userAccountManager.getUserFromOrgAndUserId(userA.orgId, userA.userId)!!
        assertFalse(stored.featureFlags.contains(Features.FEATURE_SYNC_QUEUE))
        assertEquals("refresh_userA", stored.refreshToken)
    }

    @Test
    fun test_givenManagersUserIsGone_whenQueueIsUsed_thenFeatureIsRegisteredGlobally() {
        createUsers()
        val manager = newManager(userA)
        AccountManager.get(sdk.appContext).removeAccountExplicitly(sdk.userAccountManager.buildAccount(userA))
        manager.createLocal(SOUP, account("local_1"))
        assertTrue(isGlobalRegistered())
        assertFalse(isUserRegistered(userA))
    }

    // endregion

    private fun isGlobalRegistered() = sdk.isGlobalFeatureRegistered(Features.FEATURE_SYNC_QUEUE)

    private fun isUserRegistered(user: UserAccount) =
        sdk.userAccountManager.getUserFromOrgAndUserId(user.orgId, user.userId)
            ?.featureFlags?.contains(Features.FEATURE_SYNC_QUEUE) == true

    /** Creates the manager after the flag was cleared, so that registering when it is created would be seen */
    private fun newManager(user: UserAccount?): SyncManager {
        val manager = SyncManager.getInstance(user, null, store)
        manager.restClient = FakeRestClient()
        return manager
    }

    /** Two accounts, B being the current user */
    private fun createUsers() {
        userA = buildUser("userA")
        userB = buildUser("userB")
        sdk.userAccountManager.createAccount(userA)
        sdk.userAccountManager.createAccount(userB)
        sdk.userAccountManager.clearCachedCurrentUser()
        sdk.unregisterUsedAppFeature(Features.FEATURE_SYNC_QUEUE, userA)
        sdk.unregisterUsedAppFeature(Features.FEATURE_SYNC_QUEUE, userB)
    }

    private fun buildUser(name: String): UserAccount = UserAccountBuilder.getInstance()
        .accountName(name)
        .username("$name@test.example")
        .refreshToken("refresh_$name")
        .authToken("auth_$name")
        .instanceServer("https://instance.example.com")
        .loginServer("https://login.example.com")
        .idUrl("https://login.example.com/id/00D000000000001/005_$name")
        .clientId("client")
        .orgId("00D000000000001")
        .userId("005_$name")
        .build()

    private fun removeAccounts() {
        val accountManager = AccountManager.get(sdk.appContext)
        for (account in accountManager.getAccountsByType(sdk.accountType)) {
            accountManager.removeAccountExplicitly(account)
        }
        sdk.userAccountManager.clearCachedCurrentUser()
    }

    private fun insertClean(id: String) {
        store.upsert(SOUP, account(id).put(SyncTarget.LOCAL, false), "Id", false)
    }

    private fun runSyncUp(manager: SyncManager, target: SyncUpTarget, soupName: String) {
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
