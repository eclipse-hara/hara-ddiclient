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

/**
 * Interface that customizes the client behaviour during the download phase
 */
interface DownloadBehavior {

    /**
     * Method that defines whether the client should execute a download or not.
     * @param attempt index of the next download attempt for the artifact identified by [artifactId].
     * Its value is in the [1, 2147483647] range, any attempt after 2147483647 will have index
     * 2147483647.
     * @param artifactId
     * @param previousError the error that caused the failure of the previous download attempt:
     * an error while downloading the artifact, or an I/O error while verifying or storing the
     * downloaded file. When the client stops trying, the action is closed as failed. After an
     * I/O error, this method isn't called again while a file that the client didn't create, or
     * can't remove, holds the artifact's name in the artifacts directory: another attempt would
     * fail the same way
     * @return [Try]
     */
    fun onAttempt(attempt:Int, artifactId:String, previousError:Throwable? = null): Try

    /**
     * Class that specifies whether the client should do another download attempt
     */
    sealed class Try{

        /**
         * The client has to stop trying to download the artifact
         */
        object Stop: Try()

        /**
         * The client has to try downloading the artifact after [seconds] seconds
         *
         * @param seconds the time in seconds that the client has to wait
         * before trying a download attempt
         */
        data class After(val seconds:Long): Try()
    }

}

