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
import org.testng.SkipException
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.io.File
import java.security.MessageDigest

/**
 * A whole client against [FakeDdiServer], with an I/O error on the artifacts directory: the
 * error counts as a failed download attempt, and the same client then installs the next
 * deployment. A directory in place of a file stands in for errors such as no space left on the
 * device or a read error.
 */
class HaraClientArtifactIoTest {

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
    fun aDownloadThatCanNotBeStoredFailsTheAction() {
        server.deploy(Deployment("1", artifact = Artifact(FIRST, "hello")), second())
        // Writing <md5>.md5 fails
        File(server.artifactsDir, "${md5("hello")}.md5").mkdir()
        server.startClient()

        assertFailedThenNextInstalled()
        assertNothingLeftOf("hello")
    }

    @Test
    fun aDownloadThatCanNotBeStoredIsDownloadedAgain() {
        server.deploy(Deployment("1", artifact = Artifact(FIRST, "hello")), second())
        // Writing <md5>.md5 fails once: the failed attempt removes what blocked it
        File(server.artifactsDir, "${md5("hello")}.md5").mkdir()
        server.startClient(downloadBehavior = attempts(2))

        assertEquals(server.awaitClosed("1").finished, "success", server.feedback.toString())
        assertEquals(server.downloadRequests.size, 2, server.downloadRequests.toString())
        assertEquals(File(server.artifactsDir, "${md5("hello")}.md5").readText(), md5("hello"))
    }

    @Test
    fun aDownloadRemovedBeforeItIsVerifiedFailsTheAction() {
        if (System.getProperty("os.name").startsWith("Windows")) {
            throw SkipException("Windows doesn't remove a file that is open for writing")
        }
        server.deploy(Deployment("1", artifact = Artifact(FIRST, "hello", mapOf("download" to Link.SLOW))), second())
        server.startClient()
        val partial = File(server.artifactsDir, "${md5("hello")}.downloading")
        awaitExists(partial)
        assertTrue(partial.delete())

        assertFailedThenNextInstalled()
        assertNothingLeftOf("hello")
    }

    @Test
    fun aCachedArtifactThatCanNotBeReadIsDownloadedAgain() {
        server.deploy(Deployment("1", artifact = Artifact(FIRST, "hello")), second())
        // Reading the cached <md5> fails
        File(server.artifactsDir, md5("hello")).mkdir()
        server.startClient(downloadBehavior = attempts(2))

        assertEquals(server.awaitClosed("1").finished, "success", server.feedback.toString())
        assertEquals(server.downloadRequests.size, 1, server.downloadRequests.toString())
        assertEquals(File(server.artifactsDir, "${md5("hello")}.md5").readText(), md5("hello"))
    }

    @Test
    fun aCachedArtifactThatCanNotBeReadFailsTheActionWithoutRetries() {
        server.deploy(Deployment("1", artifact = Artifact(FIRST, "hello")), second())
        File(server.artifactsDir, md5("hello")).mkdir()
        server.startClient()

        assertFailedThenNextInstalled()
        assertNothingLeftOf("hello")
    }

    private fun assertFailedThenNextInstalled() {
        assertEquals(server.awaitClosed("1").finished, "failure", server.feedback.toString())
        // The same client still handles the next deployment
        assertEquals(server.awaitClosed("2").finished, "success", server.feedback.toString())
    }

    // Neither a final artifact nor a .md5 file that a later deployment or cleanup could trust
    private fun assertNothingLeftOf(content: String) {
        val left = server.artifactsDir.list()!!.filter { it.startsWith(md5(content)) }
        assertEquals(left, emptyList<String>(), "files left by the failed attempt")
    }

    private fun second() = Deployment("2", artifact = Artifact("app.bin", "world"))

    private fun attempts(count: Int) = object : DownloadBehavior {
        override fun onAttempt(attempt: Int, artifactId: String, previousError: Throwable?) =
            if (attempt <= count) DownloadBehavior.Try.After(0) else DownloadBehavior.Try.Stop
    }

    private fun awaitExists(file: File) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!file.exists()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("$file never appeared. Feedback: ${server.feedback}")
            }
            Thread.sleep(20)
        }
    }

    private companion object {
        const val FIRST = "image.bin"

        fun md5(content: String) = MessageDigest.getInstance("MD5")
            .digest(content.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
