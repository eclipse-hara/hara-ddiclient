/*
 * Copyright © 2017-2026  Kynetics, Inc. and others
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 */

package org.eclipse.hara.ddi.api

import org.eclipse.hara.ddi.api.model.ArtifactResponse
import org.eclipse.hara.ddi.api.model.ConfigurationDataRequest
import org.eclipse.hara.ddi.api.model.CancelActionResponse
import org.eclipse.hara.ddi.api.model.CancelFeedbackRequest
import org.eclipse.hara.ddi.api.model.ControllerBaseResponse
import org.eclipse.hara.ddi.api.model.DeploymentBaseResponse
import org.eclipse.hara.ddi.api.model.DeploymentFeedbackRequest
import org.eclipse.hara.ddi.security.Authentication
import org.eclipse.hara.ddi.security.HawkbitAuthenticationRequestInterceptor
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.concurrent.Executors
import okhttp3.OkHttpClient
import org.eclipse.hara.ddiclient.api.HaraClientData
import org.slf4j.LoggerFactory
import retrofit2.HttpException
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class DdiClientDefaultImpl private constructor(private val ddiRestApi: DdiRestApi, private val tenant: String, private val controllerId: String) : DdiClient {

    override suspend fun getSoftwareModulesArtifacts(softwareModuleId: String): List<ArtifactResponse> {
        LOG.debug("getSoftwareModulesArtifacts({})", softwareModuleId)
        val artifact = ddiRestApi.getSoftwareModulesArtifacts(tenant, controllerId, softwareModuleId)
        LOG.debug("{} artifacts", artifact.size)
        return artifact
    }

    override suspend fun putConfigData(data: ConfigurationDataRequest, onSuccessConfigData: () -> Unit) {
        LOG.debug("putConfigData({})", ConfigurationDataRequest)
        val responseCode = ddiRestApi.putConfigData(tenant, controllerId, data).code()
        if (responseCode in 200 until 300) {
            onSuccessConfigData.invoke()
        }
    }

    override suspend fun getControllerActions(): ControllerBaseResponse {
        LOG.debug("getControllerActions()")
        val response = ddiRestApi.getControllerActions(tenant, controllerId)
        LOG.debug("HTTP {}", response.code())
        return handleResponse(response)
    }

    override suspend fun onControllerActionsChange(etag: String,
                                                   onChange: OnResourceChange<ControllerBaseResponse>,
                                                   onNothingChange: suspend () -> Unit) {
        LOG.debug("onDeploymentActionDetailsChange({})", etag)
        val response = ddiRestApi.getControllerActions(tenant, controllerId, etag)
        LOG.debug("HTTP {}", response.code())
        handleOnChangeResponse(response, etag, "BaseResource", onChange, onNothingChange)
    }

    override suspend fun getDeploymentActionDetails(actionId: String, historyCount: Int): DeploymentBaseResponse {
        LOG.debug("getDeploymentActionDetails($actionId, $historyCount)")
        val response = ddiRestApi.getDeploymentActionDetails(tenant, controllerId, actionId, null, historyCount)
        LOG.debug("HTTP {}", response.code())
        return handleResponse(response)
    }

    override suspend fun onDeploymentActionDetailsChange(actionId: String, historyCount: Int, etag: String, onChange: OnResourceChange<DeploymentBaseResponse>) {
        LOG.debug("onDeploymentActionDetailsChange($actionId, $historyCount, $etag)")
        val response = ddiRestApi.getDeploymentActionDetails(tenant, controllerId, actionId, null, historyCount, etag)
        LOG.debug("HTTP {}", response.code())
        handleOnChangeResponse(response, etag, "Deployment", onChange)
    }

    override suspend fun getCancelActionDetails(actionId: String): CancelActionResponse {
        LOG.debug("getCancelActionDetails($actionId)")
        val response = ddiRestApi.getCancelActionDetails(tenant, controllerId, actionId)
        LOG.debug("{}", response)
        return response
    }

    override suspend fun postDeploymentActionFeedback(actionId: String, feedback: DeploymentFeedbackRequest):Response<Unit> {
        LOG.debug("postDeploymentActionFeedback({},{})", actionId, feedback)
        return ddiRestApi.postDeploymentActionFeedback(tenant, controllerId, actionId, feedback)
    }

    override suspend fun postCancelActionFeedback(actionId: String, feedback: CancelFeedbackRequest):Response<Unit> {
        LOG.debug("postCancelActionFeedback({},{})", actionId, feedback)
        return ddiRestApi.postCancelActionFeedback(tenant, controllerId, actionId, feedback)
    }

    override suspend fun downloadArtifact(url: String): InputStream {
        LOG.debug("Starting artifact download")
        return ddiRestApi.downloadArtifact(url).byteStream()
    }

    private suspend fun <T> handleOnChangeResponse(response: Response<T>, etag: String,
                                                   resourceName: String, onChange: OnResourceChange<T>,
                                                   onNothingChange: suspend () -> Unit = {}) {
        when (response.code()) {
            in 200..299 -> {
                val newEtag = response.headers()[ETAG_HEADER] ?: ""
                LOG.info("{} is changed. Old ETag: {}, new ETag: {}", resourceName, etag, newEtag)
                onChange.invoke(response.body()!!, newEtag)
            }

            HttpURLConnection.HTTP_NOT_MODIFIED -> {
                LOG.info("{} not changed", resourceName)
                onNothingChange.invoke()
            }

            else -> throw HttpException(response)
        }
    }

    private fun <T> handleResponse(response: Response<T>): T {
        return when (response.code()) {
            in 200..299 -> response.body()!!
            else -> throw HttpException(response)
        }
    }

    companion object {
        const val ETAG_HEADER = "ETag"

        val LOG = LoggerFactory.getLogger(DdiClient::class.java)!!

        fun of(haraClientData: HaraClientData, httpBuilder:OkHttpClient.Builder): DdiClientDefaultImpl {
            val authentications = mutableListOf<Authentication>()
            with(haraClientData) {
                if (!targetToken.isNullOrBlank()) {
                    authentications.add(Authentication.newInstance(Authentication.AuthenticationType.TARGET_TOKEN_AUTHENTICATION, targetToken!!))
                }
                if (!gatewayToken.isNullOrBlank()) {
                    authentications.add(Authentication.newInstance(Authentication.AuthenticationType.GATEWAY_TOKEN_AUTHENTICATION, gatewayToken!!))
                }
                // A copy, so that the caller's builder never collects the interceptors of
                // earlier clients (and their tokens) when it is reused
                val clientBuilder = httpBuilder.build().newBuilder()
                clientBuilder.interceptors().add(0, HawkbitAuthenticationRequestInterceptor(authentications))
                val ddiRestApi = Retrofit.Builder()
                        .baseUrl(serverUrl)
                        .addConverterFactory(GsonConverterFactory.create())
                        .callbackExecutor(Executors.newSingleThreadExecutor())
                        .client(clientBuilder.build())
                        .build()
                        .create(DdiRestApi::class.java)
                return DdiClientDefaultImpl(ddiRestApi, tenant, controllerId)
            }
        }
    }
}
