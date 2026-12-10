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

import org.eclipse.hara.ddiclient.api.FakeDdiServer.Artifact
import org.eclipse.hara.ddiclient.api.FakeDdiServer.Deployment
import org.eclipse.hara.ddiclient.api.FakeDdiServer.Link
import org.testng.Assert.assertEquals
import org.testng.Assert.assertTrue
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import retrofit2.HttpException
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * A whole client against a fake DDI server, to check which artifact links the downloads use.
 * The client makes one download attempt, so a link that isn't tried shows up as a failure.
 */
class HaraClientDownloadLinksTest {

    private lateinit var server: FakeDdiServer

    @BeforeMethod
    fun setUp() {
        server = FakeDdiServer()
    }

    @AfterMethod
    fun tearDown() {
        server.close()
    }

    @Test
    fun anArtifactWithOnlyTheDownloadLinkIsDownloaded() {
        assertDownloaded(mapOf("download" to Link.WORKING))

        assertEquals(server.downloadRequests, listOf("/artifacts/1/$FILE_NAME"))
    }

    @Test
    fun theNextLinkIsTriedWhenTheFirstOneFails() {
        assertDownloaded(mapOf("download" to Link.MISSING, "download-http" to Link.WORKING))

        assertEquals(server.downloadRequests, listOf("/missing/1/$FILE_NAME", "/artifacts/1/$FILE_NAME"))
    }

    @Test
    fun theNextLinkIsTriedWhenTheFirstOneGivesTheWrongContent() {
        assertDownloaded(mapOf("download" to Link.WRONG_CONTENT, "download-http" to Link.WORKING))

        assertEquals(server.downloadRequests, listOf("/wrong-content/1/$FILE_NAME", "/artifacts/1/$FILE_NAME"))
    }

    @Test
    fun aRootRelativeLinkIsResolvedAgainstTheServerUrl() {
        assertDownloaded(mapOf("download-http" to Link.ROOT_RELATIVE))

        assertEquals(server.downloadRequests, listOf("/artifacts/1/$FILE_NAME"))
    }

    @Test
    fun anArtifactWithoutUsableLinksFailsTheAction() {
        server.deploy(Deployment("1", artifact = Artifact(FILE_NAME, CONTENT, links = emptyMap())))

        server.startClient()

        val closed = server.awaitClosed("1")
        assertEquals(closed.finished, "failure")
        assertTrue(closed.details.any { "No usable download link for $FILE_NAME" in it }, closed.details.toString())
        assertEquals(server.downloadRequests, emptyList<String>())
    }

    @Test
    fun aFailedLinkIsReportedWithoutItsErrorMessage() {
        server.deploy(Deployment("1", artifact = Artifact(FILE_NAME, CONTENT, mapOf("download" to Link.MISSING))))

        server.startClient(downloadBehavior = twoAttempts())

        assertEquals(server.awaitClosed("1").finished, "failure")
        val details = server.feedback.flatMap { it.details }
        assertTrue(details.any { "link 1 of 1: HttpException (HTTP 404)" in it }, details.toString())
        assertTrue(details.none { "/1/$FILE_NAME" in it }, details.toString())
        assertEquals(server.downloadRequests, List(2) { "/missing/1/$FILE_NAME" })
    }

    @Test
    fun aSingleLinkGivesTheDownloadBehaviorItsOwnError() {
        server.deploy(Deployment("1", artifact = Artifact(FILE_NAME, CONTENT, mapOf("download" to Link.MISSING))))
        val previousErrors = CopyOnWriteArrayList<Throwable?>()

        // Like a policy that gives up on a missing artifact
        server.startClient(downloadBehavior = object : DownloadBehavior {
            override fun onAttempt(attempt: Int, artifactId: String, previousError: Throwable?): DownloadBehavior.Try {
                previousErrors += previousError
                return when {
                    attempt > 3 -> DownloadBehavior.Try.Stop
                    (previousError as? HttpException)?.code() == 404 -> DownloadBehavior.Try.Stop
                    else -> DownloadBehavior.Try.After(0)
                }
            }
        })

        assertEquals(server.awaitClosed("1").finished, "failure")
        assertEquals(server.downloadRequests, listOf("/missing/1/$FILE_NAME"))
        assertEquals(previousErrors.map { it?.javaClass }, listOf(null, HttpException::class.java))
    }

    @Test
    fun failedLinksAreNamedByPositionNotByUrl() {
        server.deploy(Deployment("1", artifact = Artifact(FILE_NAME, CONTENT,
            mapOf("download" to Link.MISSING, "download-http" to Link.WRONG_CONTENT))))

        server.startClient(downloadBehavior = twoAttempts())

        assertEquals(server.awaitClosed("1").finished, "failure")
        val details = server.feedback.flatMap { it.details }
        assertTrue(details.any { "link 1 of 2: HttpException (HTTP 404)" in it && "link 2 of 2" in it },
            details.toString())
        assertTrue(details.none { "/1/$FILE_NAME" in it }, details.toString())
        val links = listOf("/missing/1/$FILE_NAME", "/wrong-content/1/$FILE_NAME")
        assertEquals(server.downloadRequests, links + links)
    }

    @Test
    fun anInvalidCachedArtifactWithoutUsableLinksFailsWithoutRetry() {
        File(server.artifactsDir, CONTENT_MD5).writeText("stale")
        server.deploy(Deployment("1", artifact = Artifact(FILE_NAME, CONTENT, links = emptyMap())))
        val attempts = CopyOnWriteArrayList<Pair<Int, String?>>()

        server.startClient(downloadBehavior = object : DownloadBehavior {
            override fun onAttempt(attempt: Int, artifactId: String, previousError: Throwable?): DownloadBehavior.Try {
                attempts += attempt to previousError?.javaClass?.simpleName
                return if (attempts.size == 1) DownloadBehavior.Try.After(0) else DownloadBehavior.Try.Stop
            }
        })

        val closed = server.awaitClosed("1")
        assertEquals(closed.finished, "failure", closed.details.toString())
        assertEquals(server.downloadRequests, emptyList<String>())
        val evidence = "Download policy calls: $attempts; closing feedback: ${closed.details}"
        assertTrue(attempts.isEmpty(), "Expected no retries. $evidence")
        assertTrue(closed.details.any { "No usable download link for $FILE_NAME" in it }, evidence)
    }

    @Test
    fun aValidCachedArtifactIsReusedWithoutUsableLinks() {
        File(server.artifactsDir, CONTENT_MD5).writeText(CONTENT)

        assertDownloaded(emptyMap())

        assertEquals(server.downloadRequests, emptyList<String>())
    }

    // A second attempt, so that the client reports in a feedback why the first one failed
    private fun twoAttempts() = object : DownloadBehavior {
        override fun onAttempt(attempt: Int, artifactId: String, previousError: Throwable?) =
            if (attempt <= 2) DownloadBehavior.Try.After(0) else DownloadBehavior.Try.Stop
    }

    private fun assertDownloaded(links: Map<String, Link>) {
        val installed = CompletableFuture<String>()
        server.deploy(Deployment("1", artifact = Artifact(FILE_NAME, CONTENT, links)))

        server.startClient(updaters = listOf(FakeDdiServer.updater { modules ->
            installed.complete(File(modules.single().artifacts.single().path).readText())
            Updater.UpdateResult(true)
        }))

        assertEquals(server.awaitClosed("1").finished, "success")
        assertEquals(installed.get(1, TimeUnit.SECONDS), CONTENT)
    }

    companion object {
        private const val FILE_NAME = "image.bin"
        private const val CONTENT = "hello"
        private const val CONTENT_MD5 = "5d41402abc4b2a76b9719d911017c592"
    }
}
