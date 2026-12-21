/*
 * Copyright © 2026  Eurotech S.p.A.
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.hara.ddiclient.api.actors

import org.eclipse.hara.ddiclient.api.PathResolver
import org.eclipse.hara.ddiclient.api.actors.FileDownloader.Companion.DOWNLOADING_EXTENSION
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * Removes the artifacts that the current update doesn't need from the artifacts directory.
 *
 * Only the files the client creates are removed: `<md5>`, `<md5>.md5` and `<md5>.downloading`.
 * Other files and directories are left alone, since the directory may be shared with the
 * integrator (e.g. /data/ota_package on Android). Symbolic links are never followed nor removed,
 * so nothing outside the directory is touched.
 *
 * In the artifacts directory a completed download `<md5>` and its `<md5>.md5` are removed only
 * when that `<md5>.md5` contains the md5, as the client writes it after each download: a file
 * that is only named like an artifact is kept. Release 2.0.0 didn't write `<md5>.md5`, so in its
 * layout the names are enough. An `<md5>.md5` is removed only once its `<md5>` is gone, so an
 * artifact that can't be removed is tried again by the next cleanup.
 */
internal object ArtifactsCleaner {

    private val LOG = LoggerFactory.getLogger(ArtifactsCleaner::class.java)

    private val CLIENT_FILE_NAME = Regex("([0-9a-f]{32})(\\.md5|\\.$DOWNLOADING_EXTENSION)?")

    private const val MD5_EXTENSION = ".md5"

    // Release 2.0.0 stored the artifacts in <dir>/artifacts/<actionId>/
    private val LEGACY_ACTION_DIR_NAME = Regex("[0-9]+")

    // delete is replaced only by the tests
    fun clean(dir: File, md5sToKeep: Set<String>, delete: (File) -> Boolean = File::delete) {
        deleteClientFiles(dir, { it in md5sToKeep }, checkMd5Files = true, delete)
        cleanLegacyLayout(File(dir, PathResolver.ROOT), delete)
    }

    /**
     * Removes the client's own files of the artifact [md5] from [dir], by the same rules as [clean]:
     * `<md5>.downloading`, and `<md5>` and `<md5>.md5` only when `<md5>.md5` contains the md5.
     */
    fun remove(dir: File, md5: String, delete: (File) -> Boolean = File::delete) {
        deleteClientFiles(dir, { it != md5 }, checkMd5Files = true, delete)
    }

    private fun deleteClientFiles(
        dir: File,
        keep: (String) -> Boolean,
        checkMd5Files: Boolean,
        delete: (File) -> Boolean
    ) {
        // Every file is checked before any is removed, and an <md5>.md5 is removed after its
        // <md5>: without the <md5>.md5 the <md5> would look like a file not created by the
        // client, so an <md5> that can't be removed keeps its <md5>.md5 for the next cleanup
        val (md5Files, otherFiles) = dir.listFiles()
            .orEmpty()
            .filter { isClientFileToRemove(it, keep, checkMd5Files) }
            .partition { it.name.endsWith(MD5_EXTENSION) }
        val notRemoved = otherFiles.filterNot { remove(it, delete) }.map { it.name }.toSet()
        md5Files
            .filter { it.name.removeSuffix(MD5_EXTENSION) !in notRemoved }
            .forEach { remove(it, delete) }
    }

    private fun remove(file: File, delete: (File) -> Boolean): Boolean {
        LOG.info("Removing artifact file ${file.absolutePath}")
        return delete(file).also { removed ->
            if (!removed) {
                LOG.warn("Can't remove artifact file ${file.absolutePath}")
            }
        }
    }

    private fun isClientFileToRemove(file: File, keep: (String) -> Boolean, checkMd5Files: Boolean): Boolean {
        val name = CLIENT_FILE_NAME.matchEntire(file.name) ?: return false
        val md5 = name.groupValues[1]
        if (keep(md5) || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
            return false
        }
        return when {
            !checkMd5Files -> true
            name.groupValues[2] == MD5_EXTENSION -> isMd5FileOf(file, md5)
            name.groupValues[2].isEmpty() -> isMd5FileOf(File(file.parentFile, md5 + MD5_EXTENSION), md5)
            else -> true // <md5>.downloading
        }
    }

    // Whether file is an <md5>.md5 as the client writes it
    fun isMd5FileOf(file: File, md5: String): Boolean = try {
        Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
            file.length() == md5.length.toLong() &&
            file.readText() == md5
    } catch (e: IOException) {
        LOG.warn("Can't read ${file.absolutePath}, keeping the artifact", e)
        false
    }

    private fun cleanLegacyLayout(legacyRoot: File, delete: (File) -> Boolean) {
        if (!isRealDirectory(legacyRoot)) {
            return
        }
        legacyRoot.listFiles()
            ?.filter { isRealDirectory(it) && LEGACY_ACTION_DIR_NAME.matches(it.name) }
            ?.forEach { actionDir ->
                deleteClientFiles(actionDir, { false }, checkMd5Files = false, delete)
                deleteIfEmpty(actionDir)
            }
        deleteIfEmpty(legacyRoot)
    }

    private fun isRealDirectory(file: File) = Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)

    private fun deleteIfEmpty(dir: File) {
        if (dir.list()?.isEmpty() == true && !dir.delete()) {
            LOG.warn("Can't remove directory ${dir.absolutePath}")
        }
    }
}
