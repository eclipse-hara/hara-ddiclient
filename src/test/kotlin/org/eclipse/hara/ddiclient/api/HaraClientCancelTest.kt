/*
 * Copyright © 2026  Eurotech S.p.A.
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.hara.ddiclient.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import org.eclipse.hara.ddiclient.api.FakeDdiServer.Artifact
import org.eclipse.hara.ddiclient.api.FakeDdiServer.Deployment
import org.eclipse.hara.ddiclient.api.FakeDdiServer.Link
import org.testng.Assert.assertEquals
import org.testng.Assert.assertFalse
import org.testng.Assert.assertTrue
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A whole client against [FakeDdiServer], when the server cancels an action.
 *
 * Most tests run action A and cancel action B, which the client never ran: hawkBit does that
 * when B, with a higher weight than A, is assigned and then cancelled, which puts A in canceling
 * too. The client confirms B's cancel and goes on with A, whatever A is doing.
 */
class HaraClientCancelTest {

    private lateinit var server: FakeDdiServer
    private val messages = Collections.synchronizedList(mutableListOf<MessageListener.Message>())
    private lateinit var downloadPermit: CompletableDeferred<Boolean>
    private lateinit var updatePermit: CompletableDeferred<Boolean>
    private lateinit var installing: CountDownLatch
    private lateinit var installDone: CountDownLatch

    @BeforeMethod
    fun setUp() {
        server = FakeDdiServer()
        messages.clear()
        downloadPermit = CompletableDeferred()
        updatePermit = CompletableDeferred()
        installing = CountDownLatch(1)
        installDone = CountDownLatch(1)
    }

    @AfterMethod
    fun tearDown() {
        installDone.countDown()
        server.close()
    }

    @Test
    fun aCancelWhileIdleIsConfirmed() {
        startClient()
        server.awaitPolls(2)

        server.cancel("A")

        assertEquals(server.awaitCancelFeedback("A").execution, "closed", server.cancelFeedback.toString())
        assertNoErrors()
    }

    @Test
    fun aCancelForTheDeploymentStopsIt() {
        server.deploy(Deployment("A", download = "attempt"))
        startClient()
        awaitMessage<MessageListener.Message.State.WaitingDownloadAuthorization>()

        server.cancel("A")

        assertEquals(server.awaitCancelFeedback("A").execution, "closed", server.cancelFeedback.toString())
        // The client confirms the cancel before it notifies the listeners
        awaitMessage<MessageListener.Message.State.CancellingUpdate>()
        assertNoErrors()
    }

    @Test
    fun aCancelForAnotherActionLeavesTheDeploymentWaitingForItsDownloadPermit() {
        server.deploy(Deployment("A", download = "attempt"), Deployment("B"))
        startClient()
        awaitMessage<MessageListener.Message.State.WaitingDownloadAuthorization>()

        assertOnlyBCancelled()

        downloadPermit.complete(true)
        installDone.countDown()
        assertEquals(server.awaitClosed("A").finished, "success")
        assertBNeverDownloaded()
        assertNoErrors()
    }

    @Test
    fun aCancelForAnotherActionLeavesTheDownloadingDeploymentRunning() {
        val slow = Artifact("image.bin", "hello", mapOf("download" to Link.SLOW, "download-http" to Link.SLOW))
        server.deploy(Deployment("A", artifact = slow), Deployment("B"))
        startClient()
        awaitMessage<MessageListener.Message.Event.StartDownloadFile>()

        assertOnlyBCancelled()

        installDone.countDown()
        assertEquals(server.awaitClosed("A").finished, "success")
        assertBNeverDownloaded()
        assertNoErrors()
    }

    @Test
    fun aCancelForAnotherActionLeavesTheDeploymentWaitingForItsUpdatePermit() {
        server.deploy(Deployment("A", update = "attempt"), Deployment("B"))
        startClient()
        awaitMessage<MessageListener.Message.State.WaitingUpdateAuthorization>()

        assertOnlyBCancelled()

        updatePermit.complete(true)
        installDone.countDown()
        assertEquals(server.awaitClosed("A").finished, "success")
        assertBNeverDownloaded()
        assertNoErrors()
    }

    // The regression test asked on eclipse-hara/hara-ddiclient#78
    @Test
    fun aCancelForAnotherActionLeavesTheInstallingDeploymentRunning() {
        server.deploy(Deployment("A"), Deployment("B"))
        startClient()
        assertTrue(installing.await(15, TimeUnit.SECONDS), "A never started installing")

        assertOnlyBCancelled()

        installDone.countDown()
        assertEquals(server.awaitClosed("A").finished, "success")
        assertBNeverDownloaded()
        assertNoErrors()
    }

    // The updater's answer is about the update it applies, A's
    @Test
    fun aCancelForAnotherActionIsConfirmedWhileAnUpdaterThatCantBeCancelledInstalls() {
        server.deploy(Deployment("A"), Deployment("B"))
        startClient(cancellable = false)
        assertTrue(installing.await(15, TimeUnit.SECONDS), "A never started installing")

        assertOnlyBCancelled()

        installDone.countDown()
        assertEquals(server.awaitClosed("A").finished, "success")
        assertBNeverDownloaded()
        assertNoErrors()
    }

    // hawkBit offers the cancel of A once B's cancel is confirmed; here the test lets it come
    // one poll later, to see that A was still running in between
    @Test
    fun theCancelOfTheWaitingDeploymentAfterTheOtherActionStopsIt() {
        server.deploy(Deployment("A", download = "attempt"), Deployment("B"))
        startClient()
        awaitMessage<MessageListener.Message.State.WaitingDownloadAuthorization>()

        assertOnlyBCancelled()

        server.cancel("A")
        assertEquals(server.awaitCancelFeedback("A").execution, "closed", server.cancelFeedback.toString())
        // The client confirms the cancel before it notifies the listeners
        awaitMessage<MessageListener.Message.State.CancellingUpdate>()
        assertBNeverDownloaded()
        assertNoErrors()
        assertTrue(server.feedback.none { it.execution == "closed" }, server.feedback.toString())
    }

    @Test
    fun theCancelOfTheInstallingDeploymentAfterTheOtherActionIsRejected() {
        server.deploy(Deployment("A"), Deployment("B"))
        startClient()
        assertTrue(installing.await(15, TimeUnit.SECONDS), "A never started installing")

        server.cancel("B", "A")

        assertEquals(server.awaitCancelFeedback("B").execution, "closed", server.cancelFeedback.toString())
        assertEquals(server.awaitCancelFeedback("A").execution, "rejected", server.cancelFeedback.toString())
        installDone.countDown()
        assertEquals(server.awaitClosed("A").finished, "success")
        assertBNeverDownloaded()
        assertNoErrors()
    }

    private fun startClient(cancellable: Boolean = true) {
        server.startClient(
            updaters = listOf(object : Updater {
                override fun updateIsCancellable() = cancellable

                override fun apply(modules: Set<Updater.SwModuleWithPath>, messenger: Updater.Messenger): Updater.UpdateResult {
                    installing.countDown()
                    installDone.await()
                    return Updater.UpdateResult(true)
                }
            }),
            messageListeners = listOf(object : MessageListener {
                override fun onMessage(message: MessageListener.Message) {
                    messages += message
                }
            }),
            softDeploymentPermitProvider = object : DeploymentPermitProvider {
                override fun downloadAllowed(): Deferred<Boolean> = downloadPermit
                override fun updateAllowed(): Deferred<Boolean> = updatePermit
            })
    }

    // B's cancel is confirmed, and the next poll finds the client still on A
    private fun assertOnlyBCancelled() {
        server.cancel("B")
        assertEquals(server.awaitCancelFeedback("B").execution, "closed", server.cancelFeedback.toString())
        server.awaitPolls(server.polls + 1)
        assertCancellingUpdate(false)
    }

    private inline fun <reified T : MessageListener.Message> awaitMessage(timeoutSeconds: Long = 15) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (synchronized(messages) { messages.none { it is T } }) {
            if (System.nanoTime() > deadline) {
                throw AssertionError("No ${T::class.simpleName}. Messages: $messages")
            }
            Thread.sleep(POLL_CHECK_MILLIS)
        }
    }

    private fun assertCancellingUpdate(expected: Boolean) {
        val cancelling = synchronized(messages) { messages.any { it is MessageListener.Message.State.CancellingUpdate } }
        assertEquals(cancelling, expected, "Client cancelling its update. Messages: $messages")
    }

    private fun assertBNeverDownloaded() {
        assertFalse(server.downloadRequests.any { it.contains("/B/") }, server.downloadRequests.toString())
    }

    // The next poll goes without errors too
    private fun assertNoErrors() {
        server.awaitPolls(server.polls + 1)
        val errors = synchronized(messages) { messages.filterIsInstance<MessageListener.Message.Event.Error>() }
        assertTrue(errors.isEmpty(), errors.toString())
    }

    private companion object {
        const val POLL_CHECK_MILLIS = 50L
    }
}
