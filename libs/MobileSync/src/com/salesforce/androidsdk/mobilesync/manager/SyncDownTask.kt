/*
 * Copyright (c) 2019-present, salesforce.com, inc.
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

import com.salesforce.androidsdk.mobilesync.manager.SyncManager.SyncUpdateCallback
import com.salesforce.androidsdk.mobilesync.target.SyncDownTarget
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.mobilesync.target.RefreshSyncDownTarget
import kotlin.math.max
import kotlin.math.min

/**
 * Runnable class responsible for running a sync down
 */
class SyncDownTask(syncManager: SyncManager, sync: SyncState, callback: SyncUpdateCallback?) :
    SyncTask(syncManager, sync, callback) {
    @Throws(Exception::class)
    override fun runSync() {
        val soupName = sync.soupName
        val target = sync.target as SyncDownTarget
        val mergeMode = sync.mergeMode
        try {
            runPages(target, soupName, mergeMode, sync.maxTimeStamp)
        } finally {
            target.idsToSkipOfSync = null
            target.skippedOfLastSave = emptyList()
        }
    }

    private fun runPages(target: SyncDownTarget, soupName: String, mergeMode: SyncState.MergeMode, startTimeStamp: Long) {
        var maxTimeStamp = startTimeStamp
        // With LEAVE_IF_CHANGED the time stamp stays below the oldest record or tree left alone by the save, so that a later
        // reSync fetches it again once it is no longer dirty. Run-local; Refresh computes its own cutoff and is not capped.
        // (the stamp of a skipped record without a usable date holds the time stamp at where the run started)
        var minSkipped = Long.MAX_VALUE
        val holdBackEnabled = mergeMode == SyncState.MergeMode.LEAVE_IF_CHANGED && target !is RefreshSyncDownTarget
        fun capped(timeStamp: Long): Long =
            if (minSkipped == Long.MAX_VALUE) timeStamp else min(timeStamp, max(minSkipped - 1, startTimeStamp))
        var records = target.startFetch(syncManager, maxTimeStamp)
        var countSaved = 0
        val totalSize = target.totalSize
        sync.totalSize = totalSize
        updateSync(sync, SyncState.Status.RUNNING, 0, callback)

        // An override of getIdsToSkip is read once per sync, after the first fetch and before the first save (as dev141 did)
        target.idsToSkipOfSync = if (mergeMode == SyncState.MergeMode.LEAVE_IF_CHANGED && target.hasIdsToSkipOverride()) {
            target.getIdsToSkip(syncManager, soupName)
        } else null

        while (records != null) {
            val recordsIn = records
            checkIfStopRequested()

            // Save to smartstore.
            // (LEAVE_IF_CHANGED: dirty records are skipped inside the save transaction)
            target.skippedOfLastSave = emptyList()
            target.saveRecordsToLocalStore(syncManager, soupName, recordsIn, sync.id, mergeMode)
            if (holdBackEnabled) {
                for (skipped in target.skippedOfLastSave) {
                    val stamp = target.skippedTimeStamp(skipped)
                    minSkipped = min(minSkipped, if (stamp < 0) startTimeStamp + 1 else stamp)
                }
            }
            countSaved += recordsIn.length()
            maxTimeStamp = max(maxTimeStamp, target.getLatestModificationTimeStamp(recordsIn))

            // Updating maxTimeStamp as we go if records are ordered by latest modification
            if (target.isSyncDownSortedByLatestModification) {
                sync.maxTimeStamp = capped(maxTimeStamp)
            }

            // Update sync status.
            if (countSaved < totalSize) {
                updateSync(sync, SyncState.Status.RUNNING, countSaved * 100 / totalSize, callback)
            }

            // Fetch next records, if any.
            records = target.continueFetch(syncManager)
        }

        // Updating maxTimeStamp once at the end if records are NOT ordered by latest modification
        if (!target.isSyncDownSortedByLatestModification) {
            sync.maxTimeStamp = capped(maxTimeStamp)
        }
    }
}
