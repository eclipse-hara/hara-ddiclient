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

import com.google.gson.JsonParser
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.io.File
import java.net.HttpURLConnection
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * A fake hawkBit DDI server, to test a whole client without Docker.
 *
 * Like hawkBit, it offers the deployments given to [deploy] one at a time, in order: the next one
 * once the client has closed the current one. Each deployment has one software module with one
 * artifact, served with its SHA-1, MD5 and SHA-256 hashes and, unless the artifact says otherwise,
 * both download links. The server records every deployment feedback the client sends, and
 * answers it with [feedbackStatus]. It can also ask the client to cancel actions: see [cancel].
 *
 * [startClient] starts a client against it; [close] stops those clients and the server.
 */
class FakeDdiServer : AutoCloseable {

    data class Deployment(
        val id: String,
        val download: String = "forced",
        val update: String = "forced",
        val artifact: Artifact = Artifact("image.bin", "hello"),
    )

    /**
     * An artifact and its download links: link name (`download`, `download-http`) to what the
     * link gives.
     */
    data class Artifact(
        val filename: String,
        val content: String,
        val links: Map<String, Link> = mapOf("download" to Link.WORKING, "download-http" to Link.WORKING),
    )

    /** What a download link gives. */
    enum class Link {
        /** The artifact. */
        WORKING,
        /** 404 Not Found, with the link's path in the reason phrase, like an error message that holds a URL. */
        MISSING,
        /** Content that doesn't match the artifact's hashes. */
        WRONG_CONTENT,
        /** The artifact, from a root-relative URL (no scheme or host). */
        ROOT_RELATIVE,
        /** The artifact, sent one byte a second. */
        SLOW,
    }

    /** A deployment or cancel feedback, as the client sent it. */
    data class Feedback(val actionId: String, val execution: String, val finished: String, val details: List<String>)

    private val server = MockWebServer()
    private val deployments = ConcurrentHashMap<String, Deployment>()
    private val queue = mutableListOf<Deployment>()
    private val closed = ConcurrentHashMap<String, CompletableFuture<Feedback>>()
    private val received = mutableListOf<Feedback>()
    private val cancels = mutableListOf<String>()
    private val cancelReceived = mutableListOf<Feedback>()
    private val cancelAnswered = ConcurrentHashMap<String, CompletableFuture<Feedback>>()
    private val downloads = mutableListOf<String>()
    private val pollCount = AtomicInteger()
    private val clients = mutableListOf<HaraClient>()

    /** Where the clients started by [startClient] download, unless told otherwise; deleted by [close]. */
    val artifactsDir: File = Files.createTempDirectory("hara-fake-ddi").toFile()

    /** How many times the client has polled the server so far. */
    val polls: Int
        get() = pollCount.get()

    /**
     * False (the default): every deployment answer is new to the client, so it gets the
     * deployment again on every poll. True: like hawkBit while a deployment doesn't change, the
     * answer carries an ETag, and a request that sends it back gets 304 Not Modified.
     */
    @Volatile
    var deploymentsUnchanged = false

    /**
     * The HTTP status the server answers each deployment feedback with; 200 OK by default. A
     * closing feedback ends the action whatever the answer, like hawkBit after it took the
     * feedback or found the action gone: the action is no longer offered.
     */
    @Volatile
    var feedbackStatus: (Feedback) -> Int = { HttpURLConnection.HTTP_OK }

    /** Every cancel feedback received so far, in order. */
    val cancelFeedback: List<Feedback>
        get() = synchronized(cancelReceived) { cancelReceived.toList() }

    /** Every deployment feedback received so far, in order. */
    val feedback: List<Feedback>
        get() = synchronized(received) { received.toList() }

    /** The path of every artifact download requested so far, working or not, in order. */
    val downloadRequests: List<String>
        get() = synchronized(downloads) { downloads.toList() }

    // Taken once: MockWebServer.url() waits for the server's lock, which shutdown() holds while
    // requests are still being answered
    private val serverUrl: String

    init {
        server.dispatcher = DdiDispatcher()
        server.start()
        serverUrl = server.url("/").toString().removeSuffix("/")
    }

    fun deploy(vararg deployments: Deployment) {
        deployments.forEach { this.deployments[it.id] = it }
        synchronized(queue) { queue += deployments }
    }

    /**
     * Starts a client against this server. The defaults suit a test: one download attempt, no
     * retry, and an updater that succeeds.
     */
    fun startClient(
        updaters: List<Updater> = listOf(updater { Updater.UpdateResult(true) }),
        messageListeners: List<MessageListener> = emptyList(),
        directoryForArtifactsProvider: DirectoryForArtifactsProvider = object : DirectoryForArtifactsProvider {
            override fun directoryForArtifacts() = artifactsDir
        },
        configDataProvider: ConfigDataProvider = object : ConfigDataProvider {},
        softDeploymentPermitProvider: DeploymentPermitProvider = object : DeploymentPermitProvider {},
        forceDeploymentPermitProvider: DeploymentPermitProvider = object : DeploymentPermitProvider {},
        downloadBehavior: DownloadBehavior = object : DownloadBehavior {
            override fun onAttempt(attempt: Int, artifactId: String, previousError: Throwable?) =
                if (attempt == 1) DownloadBehavior.Try.After(0) else DownloadBehavior.Try.Stop
        },
    ): HaraClient {
        val client = HaraClientDefaultImpl()
        client.init(
            HaraClientData(TENANT, CONTROLLER_ID, "$serverUrl/", gatewayToken = "token"),
            directoryForArtifactsProvider,
            configDataProvider,
            softDeploymentPermitProvider,
            messageListeners,
            updaters,
            downloadBehavior,
            forceDeploymentPermitProvider)
        synchronized(clients) { clients += client }
        client.startAsync()
        return client
    }

    /**
     * Asks the client to cancel the actions [actionIds], one at a time, in order, after any cancel
     * asked before. Like hawkBit, which links one action per poll, a poll carries only the
     * cancelAction link of the first cancel left, in place of the deploymentBase link of the
     * current deployment, whatever action that is. The client's answer ends the cancel, like in
     * hawkBit: a closed cancel ends the action too, which is no longer offered; a rejected one
     * leaves the action running, and offered in its turn.
     */
    fun cancel(vararg actionIds: String) {
        synchronized(queue) { cancels += actionIds }
    }

    /** Waits until the client answers the cancel of the action [actionId], and returns its feedback. */
    fun awaitCancelFeedback(actionId: String, timeoutSeconds: Long = 15): Feedback = try {
        cancelAnswer(actionId).get(timeoutSeconds, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
        throw AssertionError("No cancel feedback for action $actionId. Polls: $polls, cancel feedback: $cancelFeedback", e)
    }

    /** Waits until the client closes the action [actionId], and returns the closing feedback. */
    fun awaitClosed(actionId: String, timeoutSeconds: Long = 15): Feedback = try {
        closedAction(actionId).get(timeoutSeconds, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
        throw AssertionError("Action $actionId was never closed. Polls: $polls, feedback: $feedback", e)
    }

    /** Waits until the client has polled the server [count] times since it started. */
    fun awaitPolls(count: Int, timeoutSeconds: Long = 15) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (polls < count) {
            if (System.nanoTime() > deadline) {
                throw AssertionError("The client polled $polls times, not $count. Feedback: $feedback")
            }
            Thread.sleep(POLL_CHECK_MILLIS)
        }
    }

    override fun close() {
        synchronized(clients) { clients.forEach { runCatching { it.stop() } } }
        server.shutdown()
        artifactsDir.deleteRecursively()
    }

    private fun closedAction(actionId: String) = closed.computeIfAbsent(actionId) { CompletableFuture() }

    private fun cancelAnswer(actionId: String) = cancelAnswered.computeIfAbsent(actionId) { CompletableFuture() }

    private fun current(): Deployment? = synchronized(queue) { queue.firstOrNull() }

    private fun currentCancel(): String? = synchronized(queue) { cancels.firstOrNull() }

    private inner class DdiDispatcher : Dispatcher() {

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.requestUrl!!.encodedPath
            val deployment = deployments[path.removePrefix("$CONTROLLER/deploymentBase/")]
            return when {
                path == CONTROLLER -> {
                    pollCount.incrementAndGet()
                    json(controllerBase(current(), currentCancel()))
                }
                path == "$CONTROLLER/configData" -> MockResponse()
                path.startsWith("$CONTROLLER/deploymentBase/") && path.endsWith("/feedback") -> onFeedback(path, request)
                path.startsWith("$CONTROLLER/cancelAction/") && path.endsWith("/feedback") -> onCancelFeedback(path, request)
                path.startsWith("$CONTROLLER/cancelAction/") -> json(cancelActionBody(path.removePrefix("$CONTROLLER/cancelAction/")))
                deployment != null -> deploymentAnswer(deployment, request)
                path.startsWith(ARTIFACTS) -> artifact(path.removePrefix(ARTIFACTS)).also { onDownload(path) }
                path.startsWith(MISSING) -> MockResponse().setStatus("HTTP/1.1 404 Not Found $path").also { onDownload(path) }
                path.startsWith(SLOW) -> artifact(path.removePrefix(SLOW))
                    .throttleBody(1, 1, TimeUnit.SECONDS).also { onDownload(path) }
                path.startsWith(WRONG_CONTENT) -> artifact(path.removePrefix(WRONG_CONTENT))
                    .setBody("not the artifact").also { onDownload(path) }
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun onFeedback(path: String, request: RecordedRequest): MockResponse {
            val actionId = path.removePrefix("$CONTROLLER/deploymentBase/").removeSuffix("/feedback")
            val feedback = feedbackOf(actionId, request)
            synchronized(received) { received += feedback }
            if (feedback.execution == "closed") {
                // Like hawkBit: a closed action is no longer offered
                synchronized(queue) { queue.removeAll { it.id == actionId } }
                closedAction(actionId).complete(feedback)
            }
            return MockResponse().setResponseCode(feedbackStatus(feedback))
        }

        private fun onCancelFeedback(path: String, request: RecordedRequest): MockResponse {
            val actionId = path.removePrefix("$CONTROLLER/cancelAction/").removeSuffix("/feedback")
            val feedback = feedbackOf(actionId, request)
            synchronized(cancelReceived) { cancelReceived += feedback }
            if (feedback.execution == "closed" || feedback.execution == "rejected") {
                synchronized(queue) {
                    cancels.remove(actionId)
                    if (feedback.execution == "closed") {
                        // Like hawkBit: a canceled action is no longer offered
                        queue.removeAll { it.id == actionId }
                    }
                }
                cancelAnswer(actionId).complete(feedback)
            }
            return MockResponse()
        }

        private fun feedbackOf(actionId: String, request: RecordedRequest): Feedback {
            val status = JsonParser.parseString(request.body.readUtf8()).asJsonObject.getAsJsonObject("status")
            return Feedback(
                actionId,
                status.get("execution").asString,
                status.getAsJsonObject("result").get("finished").asString,
                status.getAsJsonArray("details").map { it.asString })
        }

        private fun onDownload(path: String) {
            synchronized(downloads) { downloads += path }
        }

        // <action id>/<file name>
        private fun artifact(path: String): MockResponse {
            val deployment = deployments[path.substringBefore('/')]
            return if (deployment != null && deployment.artifact.filename == path.substringAfter('/')) {
                MockResponse().setBody(deployment.artifact.content)
            } else {
                MockResponse().setResponseCode(404)
            }
        }

        private fun controllerBase(deployment: Deployment?, cancel: String?): String {
            val links = when {
                cancel != null -> """"cancelAction":{"href":"$serverUrl$CONTROLLER/cancelAction/$cancel"}"""
                deployment != null -> """"deploymentBase":{"href":"$serverUrl$CONTROLLER/deploymentBase/${deployment.id}?c=-1"}"""
                else -> ""
            }
            return """{"config":{"polling":{"sleep":"$POLLING_SLEEP"}},"_links":{$links}}"""
        }

        // Like hawkBit, the cancel action has the id of the action it stops
        private fun cancelActionBody(actionId: String) = """{"id":"$actionId","cancelAction":{"stopId":"$actionId"}}"""

        private fun deploymentBase(deployment: Deployment): String {
            val artifact = deployment.artifact
            val bytes = artifact.content.toByteArray()
            val path = "${deployment.id}/${artifact.filename}"
            val links = artifact.links.entries.joinToString(",") { (name, link) ->
                val href = when (link) {
                    Link.WORKING -> "$serverUrl$ARTIFACTS$path"
                    Link.MISSING -> "$serverUrl$MISSING$path"
                    Link.WRONG_CONTENT -> "$serverUrl$WRONG_CONTENT$path"
                    Link.SLOW -> "$serverUrl$SLOW$path"
                    Link.ROOT_RELATIVE -> "$ARTIFACTS$path"
                }
                """"$name":{"href":"$href"}"""
            }
            return """
                {"id":"${deployment.id}",
                 "deployment":{"download":"${deployment.download}","update":"${deployment.update}",
                   "maintenanceWindow":"available",
                   "chunks":[{"part":"os","version":"1.0","name":"image",
                     "artifacts":[{"filename":"${artifact.filename}",
                       "hashes":{"sha1":"${bytes.hash("SHA-1")}","md5":"${bytes.hash("MD5")}",
                                 "sha256":"${bytes.hash("SHA-256")}"},
                       "size":${bytes.size},
                       "_links":{$links}}]}]}}
            """
        }

        private fun deploymentAnswer(deployment: Deployment, request: RecordedRequest): MockResponse {
            if (!deploymentsUnchanged) {
                return json(deploymentBase(deployment))
            }
            val etag = "\"${deployment.id}\""
            return if (request.getHeader("If-None-Match") == etag) {
                MockResponse().setResponseCode(HttpURLConnection.HTTP_NOT_MODIFIED)
            } else {
                json(deploymentBase(deployment)).setHeader("ETag", etag)
            }
        }

        private fun json(body: String) = MockResponse()
            .setHeader("Content-Type", "application/hal+json")
            .setBody(body)
    }

    companion object {
        const val TENANT = "DEFAULT"
        const val CONTROLLER_ID = "fake-ddi-test"
        private const val CONTROLLER = "/$TENANT/controller/v1/$CONTROLLER_ID"
        private const val ARTIFACTS = "/artifacts/"
        private const val MISSING = "/missing/"
        private const val WRONG_CONTENT = "/wrong-content/"
        private const val SLOW = "/slow/"
        private const val POLLING_SLEEP = "00:00:01"
        private const val POLL_CHECK_MILLIS = 50L

        /** An updater whose [Updater.apply] runs [apply]. */
        fun updater(apply: (Set<Updater.SwModuleWithPath>) -> Updater.UpdateResult): Updater = TestUpdater(apply)

        private class TestUpdater(private val apply: (Set<Updater.SwModuleWithPath>) -> Updater.UpdateResult) : Updater {
            override fun apply(modules: Set<Updater.SwModuleWithPath>, messenger: Updater.Messenger) = apply(modules)
        }

        private fun ByteArray.hash(algorithm: String) =
            MessageDigest.getInstance(algorithm).digest(this).joinToString("") { "%02x".format(it) }
    }
}
