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

import org.eclipse.hara.ddiclient.api.FakeDdiServer.Deployment
import org.eclipse.hara.ddiclient.api.MessageListener.Message.Event.DeployFeedbackRequestResult
import org.testng.Assert.assertEquals
import org.testng.Assert.assertFalse
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.net.HttpURLConnection
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * A whole client against a fake DDI server that doesn't accept the closing feedback, to check
 * what the client reports and whether it sends the feedback again.
 */
class HaraClientFeedbackTest {

    private lateinit var server: FakeDdiServer
    private lateinit var closingResult: CompletableFuture<DeployFeedbackRequestResult>

    @BeforeMethod
    fun setUp() {
        server = FakeDdiServer()
        closingResult = CompletableFuture()
    }

    @AfterMethod
    fun tearDown() {
        server.close()
    }

    @Test
    fun aClosingFeedbackTheServerRefusesIsReportedAsNotDeliveredAndNotSentAgain() {
        closeActionAnswering(HttpURLConnection.HTTP_GONE)

        assertFalse(closingResult.get(RESULT_TIMEOUT_SECONDS, TimeUnit.SECONDS).success)
        server.awaitPolls(server.polls + POLLS_TO_WAIT)
        assertEquals(server.feedback.count { it.execution == "closed" }, 1)
    }

    @Test
    fun aClosingFeedbackRefusedForAuthenticationIsNotReportedAsDelivered() {
        closeActionAnswering(HttpURLConnection.HTTP_UNAUTHORIZED)

        // The client sends it again after the retry delay, at least a minute: longer than the test
        server.awaitPolls(server.polls + POLLS_TO_WAIT)
        assertFalse(closingResult.isDone, "Result reported: ${closingResult.getNow(null)}")
    }

    private fun closeActionAnswering(closingFeedbackStatus: Int) {
        server.feedbackStatus = { if (it.execution == "closed") closingFeedbackStatus else HttpURLConnection.HTTP_OK }
        server.deploy(Deployment("1"))
        server.startClient(messageListeners = listOf(object : MessageListener {
            override fun onMessage(message: MessageListener.Message) {
                if (message is DeployFeedbackRequestResult && message.closeAction) {
                    closingResult.complete(message)
                }
            }
        }))
        assertEquals(server.awaitClosed("1").finished, "success")
    }

    companion object {
        private const val RESULT_TIMEOUT_SECONDS = 15L
        private const val POLLS_TO_WAIT = 3
    }
}
