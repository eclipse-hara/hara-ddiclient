/*
 * Copyright © 2017-2026  Kynetics, Inc. and others
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.hara.ddiclient.api.actors

import kotlinx.coroutines.*
import org.eclipse.hara.ddi.api.DdiClient
import org.eclipse.hara.ddi.api.model.DeploymentFeedbackRequest
import org.eclipse.hara.ddiclient.api.MessageListener
import org.eclipse.hara.ddiclient.api.inputstream.FilterInputStreamWithProgress
import retrofit2.HttpException
import java.io.File
import java.io.IOException
import java.text.NumberFormat
import java.util.Timer
import java.util.concurrent.ArrayBlockingQueue
import kotlin.concurrent.fixedRateTimer
import org.eclipse.hara.ddiclient.api.DownloadBehavior
import java.lang.StringBuilder
import java.security.DigestInputStream
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlin.time.DurationUnit
import kotlin.time.toDuration

@OptIn(ObsoleteCoroutinesApi::class)
class FileDownloader
private constructor(
        scope: ActorScope,
        private val fileToDownload: FileToDownload,
        actionId: String
) : AbstractActor(scope) {

    private val client: DdiClient = coroutineContext[HaraClientContext]!!.ddiClient
    private val downloadBehavior: DownloadBehavior = coroutineContext[HaraClientContext]!!.downloadBehavior
    private val notificationManager = coroutineContext[NMActor]!!.ref
    private val connectionManager = coroutineContext[CMActor]!!.ref
    private var downloadJob: Job? = null
    private var downloadScope: CoroutineScope = CoroutineScope(Dispatchers.IO)

    private fun beforeStart(state: State): Receive = { msg ->
        when (msg) {

            is Message.Start -> {
                become(downloading(state))
                if (fileToDownload.destination.exists()) {
                    channel.send(Message.FileDownloaded)
                } else if (fileToDownload.urls.isEmpty()) {
                    failWithoutUsableLink()
                } else {
                    notificationManager.send(MessageListener.Message.Event.StartDownloadFile(fileToDownload.fileName))
                    tryDownload(state)
                }
            }

            else -> handleMsgDefault(msg)
        }
    }

    private fun downloading(state: State): Receive = { msg ->

        when (msg) {

            is Message.FileDownloaded -> checkMd5OfDownloadedFile()

            is Message.FileChecked -> {
                parent!!.send(Message.Success(channel, fileToDownload.md5))
                notificationManager.send(MessageListener.Message.Event.FileDownloaded(fileToDownload.fileName))
            }

            is Message.TrialExhausted -> {
                val errors = mutableListOf<String>()
                errors.add(0, "Exhausted trials of downloading (${fileToDownload.fileName}) after ${state.currentAttempt} attempts!")
                parent!!.send(Message.Error(channel, fileToDownload.md5, errors))
                notificationManager.send(MessageListener.Message.Event.Error(errors))
            }

            is Message.RetryDownload -> {
                val newState = state.copy(currentAttempt = state.nextAttempt(), errors = state.errors + msg.message)
                become(downloading(newState))
                tryDownload(newState, msg.cause, msg.message)
            }

            else -> handleMsgDefault(msg)
        }
    }

    // Retrying can't help: the links come from the deployment
    private suspend fun failWithoutUsableLink() {
        fail(listOf("No usable download link for ${fileToDownload.fileName}"))
    }

    private suspend fun fail(errors: List<String>) {
        parent!!.send(Message.Error(channel, fileToDownload.md5, errors))
        notificationManager.send(MessageListener.Message.Event.Error(errors))
    }

    // error goes to the download behavior; reason, which holds no URL, to the feedback and listeners
    private suspend fun tryDownload(state: State, error:Throwable? = null, reason: String? = null) {

        // Also after a cached file failed its MD5 check
        if (fileToDownload.urls.isEmpty()) {
            failWithoutUsableLink()
            return
        }

        when(val tryDownload = downloadBehavior.onAttempt(state.currentAttempt, "${state.actionId}-${fileToDownload.md5}", error)){

            is DownloadBehavior.Try.Stop ->  channel.send(Message.TrialExhausted)

            is DownloadBehavior.Try.After -> {
                downloadJob = downloadScope.launch {
                    if(error != null){
                        val errorMessage = "Retry download of ${fileToDownload.fileName} due to: $reason. The download will start in ${tryDownload.seconds.toDuration(DurationUnit.SECONDS)}."
                        parent!!.send(Message.Info(channel, fileToDownload.md5, errorMessage))
                        notificationManager.send(MessageListener.Message.Event.Error(listOf(errorMessage)))
                    }
                    delay(tryDownload.seconds * 1000)
                    runCatching {
                        download(state.actionId)
                        channel.send(Message.FileDownloaded)
                    }.onFailure {t ->
                        // The summary only: an error's own message or cause can hold a link's URL
                        val reason = (t as? DownloadFailedException)?.message ?: t.javaClass.simpleName
                        val previousError = (t as? DownloadFailedException)?.let { it.original ?: it } ?: t
                        channel.send(Message.RetryDownload(reason, previousError))
                        LOG.warn("Failed to download file ${fileToDownload.fileName}: $reason")
                    }
                }
            }
        }
    }

    private fun Double.toPercentage(minFractionDigits: Int = 0): String {
        val format = NumberFormat.getPercentInstance()
        format.minimumFractionDigits = minFractionDigits
        return format.format(this)
    }

    // Tries the links in order, until one gives a file with the right MD5; the attempt fails
    // only if every link fails. Logs and errors name a link by its position, never by its URL,
    // and give only the type of its error and its HTTP status, never the error's message or
    // cause, which can hold the URL: a signed link can carry credentials in its query.
    private suspend fun download(actionId: String) {
        val failures = mutableListOf<Throwable>()
        for ((index, url) in fileToDownload.urls.withIndex()) {
            try {
                val md5 = download(url, actionId)
                if (md5 == null || md5 == fileToDownload.md5) {
                    return
                }
                fileToDownload.tempFile.delete()
                throw WrongMd5Exception("wrong md5 sum ($md5)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Failed to download file ${fileToDownload.fileName} from ${linkName(index)}: ${describe(e)}")
                failures += e
            }
        }
        throw DownloadFailedException(
            failures.withIndex().joinToString("; ", "Download failed: ") { (index, e) ->
                "${linkName(index)}: ${describe(e)}"
            },
            failures.singleOrNull())
    }

    private fun linkName(index: Int) = "link ${index + 1} of ${fileToDownload.urls.size}"

    private fun describe(e: Throwable): String = when (e) {
        // Written above, holds no URL
        is WrongMd5Exception -> e.message!!
        is HttpException -> "${e.javaClass.simpleName} (HTTP ${e.code()})"
        else -> e.javaClass.simpleName
    }

    private class WrongMd5Exception(message: String) : IOException(message)

    // The download behavior gets a single link's own error, as before links were tried in turn,
    // and this summary when there are several links. The original is no cause: a logged stack
    // trace would show its message.
    private class DownloadFailedException(summary: String, val original: Throwable?) : IOException(summary)

    // Returns the MD5 of the downloaded file, or null if the download was cancelled
    private suspend fun download(url: String, actionId: String): String? {
        val file = fileToDownload.tempFile
        if (file.exists()) {
            file.delete()
        }

        val inputStream = FilterInputStreamWithProgress(client.downloadArtifact(url), fileToDownload.size)
        val digest = MessageDigest.getInstance("MD5")

        val queue = ArrayBlockingQueue(10, true, (1..9).map { it.toDouble() / 10 })

        val timer = checkDownloadProgress(inputStream, queue, actionId)

        return runCatching {
            DigestInputStream(inputStream, digest).use { inputStream ->
                file.outputStream().use { outputStream ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var progressBytes = 0L
                    var bytes = inputStream.read(buffer)
                    while (bytes >= 0) {
                        if (!downloadScope.isActive) {
                            LOG.info("Download of ${fileToDownload.fileName} was cancelled")
                            return null
                        }
                        outputStream.write(buffer, 0, bytes)
                        progressBytes += bytes
                        bytes = inputStream.read(buffer)
                    }
                }
                file.setReadable(true, false)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.also {
            timer.purge()
            timer.cancel()
        }.getOrThrow()
    }

    private fun checkDownloadProgress(
            inputStream: FilterInputStreamWithProgress,
            queue: ArrayBlockingQueue<Double>,
            actionId: String
    ): Timer {
        return fixedRateTimer("Download Checker ${fileToDownload.fileName}", true, 60_000, 60_000) {
            launch {
                val progress = inputStream.getProgress()
                val limit = queue.peek() ?: 1.0
                if (progress > limit) {
                    feedback(actionId,
                            DeploymentFeedbackRequest.Status.Execution.proceeding,
                            DeploymentFeedbackRequest.Status.Result.Progress(0, 0),
                            DeploymentFeedbackRequest.Status.Result.Finished.none,
                            "Downloading file named ${fileToDownload.fileName} " +
                                    "- ${progress.toPercentage(2)}")
                    while (progress > queue.peek() ?: 1.0 && queue.isNotEmpty()) {
                        queue.poll()
                    }
                }
                notificationManager.send(MessageListener.Message.Event.DownloadProgress(fileToDownload.fileName, progress))
            }
        }
    }

    private suspend fun feedback(id: String, execution: DeploymentFeedbackRequest.Status.Execution, progress: DeploymentFeedbackRequest.Status.Result.Progress, finished: DeploymentFeedbackRequest.Status.Result.Finished, vararg messages: String) {
        val deplFdbkReq = DeploymentFeedbackRequest.newInstance(id, execution, progress, finished, *messages)
        connectionManager.send(ConnectionManager.Companion.Message.In.DeploymentFeedback(deplFdbkReq))
    }

    private suspend fun checkMd5OfDownloadedFile() {
        launch {
            var fileAlreadyDownloaded = false
            val file = if(fileToDownload.destination.exists()) {
                LOG.info("${fileToDownload.fileName} already downloaded. Checking md5...")
                fileAlreadyDownloaded = true
                fileToDownload.destination
            } else {
                fileToDownload.tempFile
            }

            try {
                val md5 = file.md5()
                val md5CheckResult = md5 == fileToDownload.md5
                when {

                    fileAlreadyDownloaded && md5CheckResult -> {
                        parent!!.send(Message.AlreadyDownloaded(channel, fileToDownload.md5))
                    }

                    !fileAlreadyDownloaded && md5CheckResult -> {
                        store(md5)
                        channel.send(Message.FileChecked)
                    }

                    file.delete() -> channel.send(Message.RetryDownload("Downloaded file (${fileToDownload.fileName}) has wrong md5 sum ($md5)"))

                    else -> channel.send(Message.RetryDownload("Can't remove file named ${file.name}"))
                }
            } catch (e: IOException) {
                // A failed attempt, like a failed download. The client's own files of the artifact are
                // removed, so that no later deployment or cleanup takes them for a complete artifact
                val reason = "Can't verify or store the file ${fileToDownload.fileName}: ${e.javaClass.simpleName}: ${e.message}"
                LOG.warn(reason)
                ArtifactsCleaner.remove(fileToDownload.folder, fileToDownload.md5)
                val left = listOf(fileToDownload.destination, fileToDownload.destinationMd5File).filter { it.isTaken() }
                if (left.isEmpty()) {
                    channel.send(Message.RetryDownload(reason, e))
                } else {
                    // Not created by the client, or not removable: the next attempt would find it again
                    fail(listOf(reason, "Not retried: ${left.joinToString { it.name }} can't be removed from the artifacts directory"))
                }
            }
        }
    }

    // The artifact gets its final name last, once its <md5>.md5 is written: a file with the final
    // name is complete, and the cleanup recognises it as the client's
    private fun store(md5: String) {
        val md5File = fileToDownload.destinationMd5File
        if (md5File.isTaken() && !ArtifactsCleaner.isMd5FileOf(md5File, md5)) {
            throw IOException("${md5File.name} wasn't created by the client")
        }
        try {
            md5File.writeText(md5)
        } catch (e: IOException) {
            // Written in part by this attempt
            md5File.delete()
            throw e
        }
        // The rename would replace an entry the client didn't create
        if (fileToDownload.destination.isTaken()) {
            throw IOException("${fileToDownload.destination.name} is already in the artifacts directory")
        }
        if (!fileToDownload.tempFile.renameTo(fileToDownload.destination)) {
            throw IOException("Can't rename ${fileToDownload.tempFile.name} to ${fileToDownload.destination.name}")
        }
    }

    // Whether an entry has this name, a symbolic link included, even one whose target is missing
    private fun File.isTaken() = Files.exists(toPath(), NOFOLLOW_LINKS)

    override suspend fun stopActor() {
        runCatching {
            downloadJob?.let {
                LOG.debug("Cancelling download job $it")
                if (it.isActive) {
                    it.cancel()
                    downloadScope.cancel()
                }
            }
        }
        super.stopActor()
    }

    private fun State.nextAttempt():Int = if (currentAttempt == Int.MAX_VALUE) currentAttempt else currentAttempt + 1

    init {
        become(beforeStart(State(1, actionId)))
    }

    companion object {
        const val DOWNLOADING_EXTENSION = "downloading"
        fun of(
                scope: ActorScope,
                fileToDownload: FileToDownload,
                actionId: String
        ) = FileDownloader(scope, fileToDownload, actionId)

        data class FileToDownload(
                val fileName: String,
                val md5: String,
                val urls: List<String>,
                val folder: File,
                val size: Long
        ) {
            val tempFile = File(folder, "$md5.$DOWNLOADING_EXTENSION")
            val destination = File(folder, md5)
            val destinationMd5File = File(folder, "$md5.md5")
            fun onFileSaved() = tempFile.renameTo(destination)
        }

        private data class State(
            val currentAttempt: Int,
            val actionId: String,
            val errors: List<String> = emptyList()
        )

        sealed class Message {

            object Start : Message()

            object FileDownloaded : Message()
            object FileChecked : Message()
            data class RetryDownload(val message: String, val cause: Throwable? = null) : Message()
            object TrialExhausted : Message()

            data class Success(val sender: ActorRef, val md5: String) : Message()
            data class AlreadyDownloaded(val sender: ActorRef, val md5: String) : Message()
            data class Info(val sender: ActorRef, val md5: String, val message: String) : Message()
            data class Error(val sender: ActorRef, val md5: String, val message: List<String> = emptyList()) : Message()
        }

        fun File.md5(): String {
            val md = MessageDigest.getInstance("MD5")
            val sb = StringBuilder()

            inputStream().use { fis ->
                val digestInputStream = DigestInputStream(fis, md)
                val buffer = ByteArray(4096)
                while (digestInputStream.read(buffer) > -1) {}
                digestInputStream.close()
                digestInputStream.messageDigest
                    .digest()
                    .forEach {
                        sb.append(String.format("%02X", it))
                    }
            }
            return sb.toString().lowercase()
        }
    }
}
