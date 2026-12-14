/*
 * Copyright © 2017-2026  Kynetics, Inc. and others
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.hara.ddiclient.api

import org.eclipse.hara.ddi.api.model.DeploymentBaseResponse
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException

class UpdaterRegistry(private vararg val updaters: Updater) {

    fun allRequiredArtifactsFor(chunks: Set<DeploymentBaseResponse.Deployment.Chunks>): Set<Updater.Hashes> {
        val swModules = chunks.map { convert(it) }.toSet()
        return updaters.flatMap { u ->
            u.call("requiredSoftwareModulesAndPriority") { requiredSoftwareModulesAndPriority(swModules) }
                    .swModules.flatMap { it.hashes } }.toSet()
    }

    /**
     * The updaters with the software modules each one applies, in ascending order of priority;
     * those with the same priority keep the order they were registered in.
     */
    fun allUpdatersWithSwModulesOrderedForPriority(chunks: Set<DeploymentBaseResponse.Deployment.Chunks>): List<UpdaterWithSwModule> {

        val swModules = chunks.map { convert(it) }.toSet()

        return updaters.map { u ->
            val appl = u.call("requiredSoftwareModulesAndPriority") { requiredSoftwareModulesAndPriority(swModules) }
            UpdaterWithSwModule(appl.priority, u, appl.swModules.map { swm ->
                swModules.find {
                    with(swm) {
                        it.name == name &&
                                it.type == type &&
                                it.version == version
                    }
                }!!
            }.toSet())
        }.sortedBy { it.priority } // stable: equal priorities keep the registration order
    }

    /**
     * Keeps the binary signature this method had when it returned a [Set], for code compiled
     * against an earlier version. A set merges updaters that compare equal and select the same
     * modules with the same priority: use the version that returns a [List].
     */
    @Deprecated(
        "Returns a Set, which merges updaters that compare equal. Use the version that returns a List.",
        level = DeprecationLevel.HIDDEN
    )
    @JvmName("allUpdatersWithSwModulesOrderedForPriority")
    fun allUpdatersWithSwModulesOrderedForPriorityAsSet(chunks: Set<DeploymentBaseResponse.Deployment.Chunks>): Set<UpdaterWithSwModule> =
        allUpdatersWithSwModulesOrderedForPriority(chunks).toCollection(LinkedHashSet())

    // An updater that fails to answer is treated as not cancellable
    fun currentUpdateIsCancellable(): Boolean {
        return updaters.map { u ->
            try {
                u.call("updateIsCancellable") { updateIsCancellable() }
            } catch (e: UpdaterException) {
                false
            }
        }.reduce { acc, value -> acc && value }
    }

    data class UpdaterWithSwModule(val priority: Int, val updater: Updater, val softwareModules: Set<Updater.SwModule>)

    private fun convert(cnk: DeploymentBaseResponse.Deployment.Chunks): Updater.SwModule =
            Updater.SwModule(
                    cnk.metadata?.map { convert(it) }?.toSet(),
                    cnk.part,
                    cnk.name,
                    cnk.version,
                    cnk.artifacts.map { convert(it) }.toSet())

    private fun convert(mtdt: DeploymentBaseResponse.Deployment.Chunks.Metadata): Updater.SwModule.Metadata =
            Updater.SwModule.Metadata(
                    mtdt.key,
                    mtdt.value)

    private fun convert(artfct: DeploymentBaseResponse.Deployment.Chunks.Artifact): Updater.SwModule.Artifact =
            Updater.SwModule.Artifact(
                    artfct.filename,
                    Updater.Hashes(
                            artfct.hashes.sha1,
                            artfct.hashes.md5),
                    artfct.size)
}

/**
 * Thrown in place of any error raised by [Updater] code, so that the actor calling it can fail
 * the current action instead of exiting and leaving the client stuck.
 */
internal class UpdaterException(message: String, cause: Throwable) : Exception(message, cause) {
    constructor(updater: Updater, method: String, cause: Throwable) :
        this("${updater.javaClass.name}.$method failed: ${cause.javaClass.name}: ${cause.message}", cause)
}

private val LOG = LoggerFactory.getLogger(UpdaterRegistry::class.java)

/**
 * Runs [block] on an updater, wrapping what it throws in an [UpdaterException].
 * Cancellation and JVM errors (out of memory, stack overflow) are rethrown unchanged.
 */
internal fun <T> Updater.call(method: String, block: Updater.() -> T): T =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: VirtualMachineError) {
        throw e
    } catch (t: Throwable) {
        val e = UpdaterException(this, method, t)
        LOG.error(e.message, t)
        throw e
    }
