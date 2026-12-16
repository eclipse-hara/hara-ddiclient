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
import org.eclipse.hara.ddiclient.api.FakeDdiServer.Deployment
import org.testng.Assert.assertEquals
import org.testng.Assert.assertTrue
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.util.Collections

/**
 * A whole client against [FakeDdiServer], when the server cancels a deployment.
 *
 * The deployment downloads only with a permit that never comes, so the client is still waiting
 * when the cancel arrives, and stops the deployment.
 */
class HaraClientCancelTest {

    private lateinit var server: FakeDdiServer
    private val errors = Collections.synchronizedList(mutableListOf<List<String>>())

    @BeforeMethod
    fun setUp() {
        server = FakeDdiServer()
        errors.clear()
    }

    @AfterMethod
    fun tearDown() {
        server.close()
    }

    @Test
    fun aCancelAfterTheDeploymentStopsIt() {
        server.deploy(Deployment("1", download = "attempt", update = "attempt"))
        startClient()
        server.awaitPolls(2)

        server.cancelAction = "1"

        assertEquals(server.awaitCancelFeedback("1").execution, "closed", server.cancelFeedback.toString())
        assertNoErrors()
    }

    // The DDI links allow a deploymentBase link and a cancelAction link in the same poll
    @Test
    fun aCancelNextToTheDeploymentStopsIt() {
        server.deploy(Deployment("1", download = "attempt", update = "attempt"))
        server.cancelNextToDeployment = true
        server.cancelAction = "1"

        startClient()

        assertEquals(server.awaitCancelFeedback("1").execution, "closed", server.cancelFeedback.toString())
        assertNoErrors()
    }

    private fun startClient() {
        server.startClient(
            messageListeners = listOf(object : MessageListener {
                override fun onMessage(message: MessageListener.Message) {
                    if (message is MessageListener.Message.Event.Error) {
                        errors += message.details
                    }
                }
            }),
            softDeploymentPermitProvider = object : DeploymentPermitProvider {
                override fun downloadAllowed(): Deferred<Boolean> = CompletableDeferred()
            })
    }

    // The next poll goes without errors too
    private fun assertNoErrors() {
        server.awaitPolls(server.polls + 1)
        assertTrue(errors.isEmpty(), errors.toString())
    }
}
