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
import org.testng.Assert.assertFalse
import org.testng.Assert.assertTrue
import org.testng.SkipException
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

/**
 * A whole client against [FakeDdiServer], with an I/O error on the artifacts directory. The error
 * counts as a failed download attempt: the client removes only its own files of the artifact, and
 * doesn't retry while a file it can't remove holds the artifact's name. What the failed attempt
 * leaves is checked before the next deployment, which the same client then installs.
 */
class HaraClientArtifactIoTest {

    private lateinit var server: FakeDdiServer
    private lateinit var outside: File

    @BeforeMethod
    fun setUp() {
        server = FakeDdiServer()
        File(server.artifactsDir, NOTES).writeText("integrator")
        outside = Files.createTempDirectory("hara-artifact-io-outside").toFile()
    }

    @AfterMethod
    fun tearDown() {
        server.close()
        outside.deleteRecursively()
    }

    @Test
    fun aDownloadRemovedBeforeItIsVerifiedIsDownloadedAgain() {
        skipOnWindows()
        server.deploy(Deployment("1", artifact = slowHello()))
        server.startClient(downloadBehavior = attempts(2))
        removePartialDownload()

        assertEquals(server.awaitClosed("1").finished, "success", server.feedback.toString())
        assertEquals(server.downloadRequests.size, 2, server.downloadRequests.toString())
        assertLeft(HELLO, "$HELLO.md5", NOTES)
        assertEquals(File(server.artifactsDir, "$HELLO.md5").readText(), HELLO)
    }

    @Test
    fun aDownloadRemovedBeforeItIsVerifiedFailsTheActionWithoutRetries() {
        skipOnWindows()
        server.deploy(Deployment("1", artifact = slowHello()))
        server.startClient()
        removePartialDownload()

        assertEquals(server.awaitClosed("1").finished, "failure", server.feedback.toString())
        assertLeft(NOTES)
        assertNextInstalled()
    }

    @Test
    fun aDirectoryInPlaceOfTheMd5FileIsLeftAloneAndFailsTheAction() {
        // Writing <md5>.md5 fails, and retrying can't help
        File(server.artifactsDir, "$HELLO.md5").mkdir()
        server.deploy(Deployment("1", artifact = Artifact(FIRST, "hello")))
        server.startClient(downloadBehavior = attempts(2))

        assertFailedNotRetried("$HELLO.md5")
        assertEquals(server.downloadRequests.size, 1, server.downloadRequests.toString())
        assertLeft("$HELLO.md5", NOTES)
        assertNextInstalled()
    }

    @Test
    fun aDirectoryInPlaceOfACachedArtifactIsLeftAloneAndFailsTheAction() {
        // Reading the cached <md5> fails, and retrying can't help
        File(server.artifactsDir, HELLO).mkdir()
        server.deploy(Deployment("1", artifact = Artifact(FIRST, "hello")))
        server.startClient(downloadBehavior = attempts(2))

        assertFailedNotRetried(HELLO)
        assertEquals(server.downloadRequests.size, 0, server.downloadRequests.toString())
        assertLeft(HELLO, NOTES)
        assertNextInstalled()
    }

    @Test
    fun aDanglingLinkInPlaceOfTheMd5FileIsLeftAloneAndFailsTheAction() {
        // Writing <md5>.md5 would write through the link
        val target = File(outside, "target")
        danglingLink("$HELLO.md5", target)
        server.deploy(Deployment("1", artifact = Artifact(FIRST, "hello")))
        server.startClient(downloadBehavior = attempts(2))

        assertFailedNotRetried("$HELLO.md5")
        assertEquals(server.downloadRequests.size, 1, server.downloadRequests.toString())
        assertLeft("$HELLO.md5", NOTES)
        assertTrue(Files.isSymbolicLink(File(server.artifactsDir, "$HELLO.md5").toPath()))
        assertFalse(target.exists(), "written through the link")
        assertNextInstalled()
    }

    @Test
    fun aDanglingLinkInPlaceOfTheArtifactIsLeftAloneAndFailsTheAction() {
        // Storing the download would replace the link
        danglingLink(HELLO, File(outside, "target"))
        server.deploy(Deployment("1", artifact = Artifact(FIRST, "hello")))
        server.startClient(downloadBehavior = attempts(2))

        assertFailedNotRetried(HELLO)
        assertEquals(server.downloadRequests.size, 1, server.downloadRequests.toString())
        assertLeft(HELLO, NOTES)
        assertTrue(Files.isSymbolicLink(File(server.artifactsDir, HELLO).toPath()))
        assertNextInstalled()
    }

    private fun danglingLink(name: String, target: File) {
        try {
            Files.createSymbolicLink(File(server.artifactsDir, name).toPath(), target.toPath())
        } catch (e: UnsupportedOperationException) {
            throw SkipException("Symbolic links not supported: $e")
        } catch (e: IOException) {
            // Windows without the privilege to create symbolic links
            throw SkipException("Can't create a symbolic link: $e")
        }
    }

    private fun assertFailedNotRetried(blocking: String) {
        val closed = server.awaitClosed("1")
        assertEquals(closed.finished, "failure", server.feedback.toString())
        assertTrue(closed.details.any { "Not retried: $blocking can't be removed" in it }, closed.details.toString())
    }

    // Before the next deployment, whose own cleanup could hide what the failed attempt left
    private fun assertLeft(vararg names: String) {
        assertEquals(server.artifactsDir.list()!!.toSet(), names.toSet())
    }

    // The same client handles the next deployment
    private fun assertNextInstalled() {
        server.deploy(Deployment("2", artifact = Artifact("app.bin", "world")))
        assertEquals(server.awaitClosed("2").finished, "success", server.feedback.toString())
    }

    private fun removePartialDownload() {
        val partial = File(server.artifactsDir, "$HELLO.downloading")
        val deadline = System.currentTimeMillis() + 10_000
        while (!partial.exists()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("$partial never appeared. Feedback: ${server.feedback}")
            }
            Thread.sleep(20)
        }
        assertTrue(partial.delete())
    }

    private fun skipOnWindows() {
        if (System.getProperty("os.name").startsWith("Windows")) {
            throw SkipException("Windows doesn't remove a file that is open for writing")
        }
    }

    private fun slowHello() = Artifact(FIRST, "hello", mapOf("download" to Link.SLOW))

    private fun attempts(count: Int) = object : DownloadBehavior {
        override fun onAttempt(attempt: Int, artifactId: String, previousError: Throwable?) =
            if (attempt <= count) DownloadBehavior.Try.After(0) else DownloadBehavior.Try.Stop
    }

    private companion object {
        const val FIRST = "image.bin"
        const val NOTES = "notes.txt"
        val HELLO = md5("hello")

        fun md5(content: String) = MessageDigest.getInstance("MD5")
            .digest(content.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
