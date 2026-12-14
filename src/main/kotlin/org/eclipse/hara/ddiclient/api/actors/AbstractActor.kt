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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.actor
import org.eclipse.hara.ddi.api.DdiClient
import org.eclipse.hara.ddiclient.api.PathResolver
import org.eclipse.hara.ddiclient.api.UpdaterRegistry
import org.eclipse.hara.ddiclient.api.ConfigDataProvider
import org.eclipse.hara.ddiclient.api.DeploymentPermitProvider
import org.eclipse.hara.ddiclient.api.DownloadBehavior
import org.eclipse.hara.ddiclient.api.MessageListener
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

typealias Receive = suspend (Any) -> Unit

typealias ActorRef = SendChannel<Any>

@OptIn(ObsoleteCoroutinesApi::class)
typealias ActorScope = kotlinx.coroutines.channels.ActorScope<Any>

val EmptyReceive: Receive = {}

@OptIn(ObsoleteCoroutinesApi::class, ExperimentalCoroutinesApi::class)
abstract class AbstractActor protected constructor(private val actorScope: ActorScope) : ActorScope by actorScope {

    private var __receive__: Receive = EmptyReceive

    private val children: MutableMap<String, ActorRef> = emptyMap<String, ActorRef>().toMutableMap()

    protected fun child(name: String) = children[name]

    protected fun become(receive: Receive) { __receive__ = receive }

    protected val LOG = LoggerFactory.getLogger(this::class.java)

    protected suspend fun handleMsgDefault(msg: Any) {
        when (msg) {
           is ConnectionManager.Companion.Message.In.Stop -> {
               stopActor()
           }
            else -> unhandled(msg)
        }
    }

    private fun unhandled(msg: Any) {
        if (LOG.isWarnEnabled) {
            LOG.warn("received unexpected message ${msg.javaClass.simpleName} in ${coroutineContext[CoroutineName]} actor")
        }
    }

    protected val parent: ActorRef? = coroutineContext[ParentActor]?.ref

    protected val name: String = coroutineContext[CoroutineName]!!.name

    protected open suspend fun stopActor() {
        forEachActorNode { it.send(ConnectionManager.Companion.Message.In.Stop) }
        channel.close()
    }

    protected open fun beforeCloseChannel() {
        children.forEach { (_, c) -> c.close() }
    }

    protected suspend fun forEachActorNode(ope: suspend (ActorRef) -> Unit) {
            children.forEach { (_, actorRef) -> ope(actorRef) }
    }

    override val channel: Channel<Any> = object : Channel<Any> by actorScope.channel {
        override suspend fun send(element: Any) {
            actorScope.channel.sendMessageToChannelIfOpen(element, name)
        }

        override fun close(cause: Throwable?): Boolean {
            beforeCloseChannel()
            return actorScope.channel.close(cause)
        }
    }

    protected fun <T : AbstractActor> actorOf(
        name: String,
        context: CoroutineContext = EmptyCoroutineContext,
        capacity: Int = 3,
        start: CoroutineStart = CoroutineStart.DEFAULT,
        onCompletion: CompletionHandler? = null,
        block: suspend (ActorScope) -> T
    ): ActorRef {
        val childRef = actorScope.actor<Any>(
                Dispatchers.IO.plus(CoroutineName(name)).plus(ParentActor(this.channel)).plus(context),
                capacity, start, onCompletion) { __workflow__(LOG, block)() }
        children.put(name, childRef)
        return childRef
    }

    companion object {

        private suspend fun <T: AbstractActor>processMessages(actorScope: ActorScope, actor:T) = runCatching{
            for (message in actorScope.channel) { actor.__receive__(message) }
            actor.LOG.info("Actor {} exiting.", actor.name)
        }.onFailure { t ->
            actor.LOG.error("Error processing message in actor {}, actor exiting. error: {} message: {}", actor.name, t.javaClass, t.message)
            actor.LOG.debug(t.message, t)
            if (actor.parent != null) {
                actor.parent.send(ActorException(actor.name, actor.channel, t))
            } else {
                throw t
            }
        }

        private fun <T : AbstractActor> __workflow__(logger: Logger, block: suspend (ActorScope) -> T): suspend ActorScope.() -> Unit = {
            runCatching {
                block(this).also { actor -> actor.LOG.info("Actor {} created.", actor.name)  }
            }.onSuccess {
                    actor -> processMessages(this, actor)
            }.onFailure { t ->
                val name = coroutineContext[CoroutineName]?.name
                val parent = coroutineContext[ParentActor]?.ref
                logger.error("Error creating actor ${name ?: "Unknown"}. error: ${t.javaClass} message: ${t.message}")
                if (parent != null) {
                    parent.send(ActorCreationException(name ?: "Unknown", channel, t))
                } else {
                    throw t
                }
            }
        }

        @OptIn(DelicateCoroutinesApi::class)
        fun <T : AbstractActor> actorOf(
            name: String,
            context: CoroutineContext = EmptyCoroutineContext,
            capacity: Int = 3,
            start: CoroutineStart = CoroutineStart.DEFAULT,
            onCompletion: CompletionHandler? = null,
            scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
            block: suspend (ActorScope) -> T
        ): ActorRef =
                scope.actor(Dispatchers.IO.plus(CoroutineName(name)).plus(context), capacity, start, onCompletion) {
                    __workflow__(LoggerFactory.getLogger(AbstractActor::class.java), block)()
                }
    }
}

data class HaraClientContext(
    val ddiClient: DdiClient,
    val registry: UpdaterRegistry,
    val configDataProvider: ConfigDataProvider,
    val pathResolver: PathResolver,
    val softDeploymentPermitProvider: DeploymentPermitProvider,
    val messageListeners: List<MessageListener>,
    val downloadBehavior: DownloadBehavior,
    val forceDeploymentPermitProvider: DeploymentPermitProvider,
    val serverUrl: String
) : AbstractCoroutineContextElement(HaraClientContext) {
    companion object Key : CoroutineContext.Key<HaraClientContext>
}

data class ParentActor(val ref: ActorRef) : AbstractCoroutineContextElement(ParentActor) {
    companion object Key : CoroutineContext.Key<ParentActor>
    override fun toString(): String = "ParentActor($ref)"
}

class ActorException(val actorName: String, val actorRef: ActorRef, throwable: Throwable) : Exception(throwable)
class ActorCreationException(val actorName: String, val actorRef: ActorRef, throwable: Throwable) : Exception(throwable)


@OptIn(ExperimentalCoroutinesApi::class)
suspend fun SendChannel<Any>.sendMessageToChannelIfOpen(message: Any,
                                                        name: String = this.toString()) {
    val logger = LoggerFactory.getLogger(this::class.java)
    if (isClosedForSend) {
        logger.debug("Channel is close for send. Message {} isn't sent to actor {}.",
            message.javaClass.simpleName, name)
    } else {
        logger.debug("Send message {} to actor {}.", message.javaClass.simpleName, name)
        send(message)
    }
}