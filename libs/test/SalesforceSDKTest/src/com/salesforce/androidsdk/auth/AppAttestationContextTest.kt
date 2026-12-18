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
package com.salesforce.androidsdk.auth

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.salesforce.androidsdk.app.SalesforceSDKManager
import com.salesforce.androidsdk.auth.AppAttestationContext.captureAppAttestationTransaction
import com.salesforce.androidsdk.auth.AppAttestationContext.takeAppAttestationTransactionForCodeExchange
import com.salesforce.androidsdk.auth.AppAttestationContext.withAppAttestationTransaction
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.Controller
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestBeginOperation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestBindOperation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestCurrentOperation
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestInstall
import com.salesforce.androidsdk.auth.AppAttestationTestHooks.appAttestationTestRestoreOperation
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors.newFixedThreadPool
import java.util.concurrent.TimeUnit.SECONDS

/**
 * Exercises production enablement snapshots and inactive/active hook contracts.
 *
 * This is for test purposes only and not intended for production use.
 */
@RunWith(AndroidJUnit4::class)
class AppAttestationContextTest {

    /**
     * Previously installed App Attestation test controller.
     *
     * This is for test purposes only and not intended for production use.
     */
    private var previousController: Controller? = null

    /**
     * Saves and clears the installed App Attestation test controller.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Before fun setUp() { previousController = replaceAppAttestationTestController(null) }

    /**
     * Restores the previously installed App Attestation test controller.
     *
     * This is for test purposes only and not intended for production use.
     */
    @After fun tearDown() { replaceAppAttestationTestController(previousController) }

    /**
     * Verifies SDK callbacks cannot receive or substitute OAuth HTTP messages.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenSdkStageCallbacks_whenInspectingContract_thenOAuthMessagesAreExcluded() {
        val messageTypes = setOf("okhttp3.Request", "okhttp3.Response")
        val exposedTypes = AppAttestationTestHooks.Operation::class.java.methods.flatMap {
            it.parameterTypes.toList() + it.returnType
        }
        assertFalse(exposedTypes.any { it.name in messageTypes })
    }

    /**
     * Verifies that inactive hooks create no test reservation or operation.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenNoController_whenCapturing_thenOnlyRuntimeSettingIsRetained() {
        val manager = mockk<SalesforceSDKManager> { every { appAttestationEnabled } returns true }
        val attestationTransaction = captureAppAttestationTransaction(manager)
        assertTrue(attestationTransaction.enabled)
        assertNull(attestationTransaction.testReservation)
        assertNull(appAttestationTestBeginOperation("refresh_token", "owner", null, true, null))
        assertNull(appAttestationTestCurrentOperation())
    }

    /**
     * Verifies one-time transfer of the browser's captured disabled setting.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenBrowserCapture_whenFlagChanges_thenCodeExchangeRetainsCapturedValue() {
        val manager = mockk<SalesforceSDKManager> { every { appAttestationEnabled } returns false }
        val attestationTransaction = captureAppAttestationTransaction(manager)
        every { manager.appAttestationEnabled } returns true
        withAppAttestationTransaction(attestationTransaction) {
            assertNull(takeAppAttestationTransactionForCodeExchange("refresh_token"))
            assertFalse(requireNotNull(takeAppAttestationTransactionForCodeExchange("authorization_code")).enabled)
            assertNull(takeAppAttestationTransactionForCodeExchange("authorization_code"))
        }
    }

    /**
     * Verifies restoration of an outer browser context after a nested failure.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenNestedBrowserContext_whenBlockThrows_thenPreviousCaptureIsRestored() {
        val outer = AppAttestationTransaction(true, null)
        val inner = AppAttestationTransaction(false, null)
        withAppAttestationTransaction(outer) {
            assertThrows(IllegalStateException::class.java) {
                withAppAttestationTransaction(inner) { error("synthetic-block-failure") }
            }
            assertSame(outer, takeAppAttestationTransactionForCodeExchange("authorization_code"))
        }
        assertNull(takeAppAttestationTransactionForCodeExchange("authorization_code"))
    }

    /**
     * Verifies opaque reservation forwarding and operation binding restoration.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenController_whenCapturingAndBinding_thenStateIsDelegatedAndRestored() {
        val controller = RecordingAppAttestationController()
        replaceAppAttestationTestController(controller)
        val manager = mockk<SalesforceSDKManager> { every { appAttestationEnabled } returns true }
        val attestationTransaction = captureAppAttestationTransaction(manager)
        assertSame(controller.reservations.single(), attestationTransaction.testReservation)
        val operation = requireNotNull(appAttestationTestBeginOperation(
            "authorization_code", "owner", null, attestationTransaction.enabled, attestationTransaction.testReservation,
        ))
        assertSame(controller.reservations.single(), controller.operations.single().reservation)
        val previousOperation = appAttestationTestBindOperation(operation)
        try { assertSame(operation, appAttestationTestCurrentOperation()) }
        finally { appAttestationTestRestoreOperation(operation, previousOperation) }
        assertNull(appAttestationTestCurrentOperation())
    }

    /**
     * Verifies that reverse-order browser exchanges transfer each distinct
     * reservation and captured appAttestationEnabled value exactly once.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenInterleavedBrowserCaptures_whenExchanged_thenReservationsRemainDistinct() {
        val controller = RecordingAppAttestationController()
        replaceAppAttestationTestController(controller)
        val manager = mockk<SalesforceSDKManager> { every { appAttestationEnabled } returns true }
        val first = captureAppAttestationTransaction(manager)
        every { manager.appAttestationEnabled } returns false
        val second = captureAppAttestationTransaction(manager)
        assertEquals(2, controller.reservations.size)
        assertNotSame(first.testReservation, second.testReservation)
        for ((attestationTransaction, owner) in listOf(second to "second-owner", first to "first-owner")) {
            withAppAttestationTransaction(attestationTransaction) {
                assertNull(takeAppAttestationTransactionForCodeExchange("refresh_token"))
                val captured = requireNotNull(takeAppAttestationTransactionForCodeExchange("authorization_code"))
                appAttestationTestBeginOperation("authorization_code", owner, null,
                    captured.enabled, captured.testReservation)
                assertNull(takeAppAttestationTransactionForCodeExchange("authorization_code"))
            }
        }
        assertEquals(listOf("second-owner", "first-owner"),
            controller.operations.map { it.credentialsIdentifier })
        assertEquals(listOf(false, true), controller.operations.map { it.enabled })
        assertSame(controller.reservations[1], controller.operations[0].reservation)
        assertSame(controller.reservations[0], controller.operations[1].reservation)
        assertNull(takeAppAttestationTransactionForCodeExchange("authorization_code"))
    }

    /**
     * Verifies simultaneous browser captures retain distinct reservations,
     * captured appAttestationEnabled values and thread-bound test operations.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenParallelBrowserCaptures_whenBound_thenTransactionsRemainIsolated() {
        val controller = RecordingAppAttestationController()
        replaceAppAttestationTestController(controller)
        val workers = newFixedThreadPool(2)
        val bound = CyclicBarrier(2)
        try {
            val results = listOf(true, false).mapIndexed { index, enabled ->
                workers.submit {
                    val owner = "owner-$index"
                    val manager = mockk<SalesforceSDKManager> {
                        every { appAttestationEnabled } returns enabled
                    }
                    val transaction = captureAppAttestationTransaction(manager)
                    every { manager.appAttestationEnabled } returns !enabled
                    withAppAttestationTransaction(transaction) {
                        val operation = requireNotNull(appAttestationTestBeginOperation(
                            "authorization_code", owner, null, transaction.enabled,
                            transaction.testReservation,
                        ))
                        val previousOperation = appAttestationTestBindOperation(operation)
                        try {
                            bound.await(5, SECONDS)
                            assertSame(operation, appAttestationTestCurrentOperation())
                            assertSame(transaction,
                                takeAppAttestationTransactionForCodeExchange("authorization_code"))
                            assertNull(takeAppAttestationTransactionForCodeExchange("authorization_code"))
                            assertEquals(enabled, transaction.enabled)
                            operation.onFinished()
                            bound.await(5, SECONDS)
                        } finally {
                            appAttestationTestRestoreOperation(operation, previousOperation)
                        }
                    }
                    assertNull(appAttestationTestCurrentOperation())
                    assertNull(takeAppAttestationTransactionForCodeExchange("authorization_code"))
                }
            }
            results.forEach { it.get(10, SECONDS) }
            assertEquals(2, controller.operations.size)
            assertEquals(2, controller.reservations.size)
            val first = controller.operations.single { it.credentialsIdentifier == "owner-0" }
            val second = controller.operations.single { it.credentialsIdentifier == "owner-1" }
            assertTrue(first.enabled)
            assertFalse(second.enabled)
            assertNotSame(first.reservation, second.reservation)
            assertTrue(controller.reservations.containsAll(listOf(first.reservation, second.reservation)))
            assertEquals(1, first.finishes)
            assertEquals(1, second.finishes)
            assertNull(appAttestationTestCurrentOperation())
        } finally {
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, SECONDS))
        }
    }

    /**
     * Verifies explicit installation activates App Attestation test callbacks
     * and delegates operation creation to the supplied controller.
     *
     * This is for test purposes only and not intended for production use.
     */
    @Test fun test_givenController_whenExplicitlyInstalled_thenOperationsAreDelegated() {
        assertNull(appAttestationTestBeginOperation("refresh_token", "owner", null, true, null))
        val controller = RecordingAppAttestationController()
        appAttestationTestInstall(controller)
        val operation = appAttestationTestBeginOperation("refresh_token", "owner", null, true, null)
        assertSame(controller.operations.single(), operation)
        assertEquals("owner", controller.operations.single().credentialsIdentifier)
        assertTrue(controller.operations.single().enabled)
    }
}
