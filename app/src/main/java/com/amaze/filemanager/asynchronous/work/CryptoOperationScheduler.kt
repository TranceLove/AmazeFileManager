/*
 * Copyright (C) 2014-2026 Arpit Khurana <arpitkh96@gmail.com>, Vishal Nehra <vishalmeham2@gmail.com>,
 * Emmanuel Messulam<emmanuelbendavid@gmail.com>, Raymond Lai <airwave209gt at gmail.com> and Contributors.
 *
 * This file is part of Amaze File Manager.
 *
 * Amaze File Manager is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.amaze.filemanager.asynchronous.work

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.OperationRequest
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.utils.security.OperationCredentialStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.UUID

class CryptoOperationScheduler(
    private val repository: OperationRepository,
    private val credentialStore: OperationCredentialStore,
    private val enqueueWork: suspend (String, OneTimeWorkRequest) -> Unit,
) {
    suspend fun enqueueEncrypt(
        request: EncryptRequest,
        credential: CharArray,
        displayName: String,
    ): String {
        val operationId = UUID.randomUUID().toString()
        try {
            val persistedRequest = request.copy(credentialReference = operationId)
            return enqueue(
                operationId,
                persistedRequest,
                credential,
                displayName,
                OneTimeWorkRequestBuilder<EncryptWorker>()
                    .setInputData(workDataOf(CryptWorker.INPUT_OPERATION_ID to operationId))
                    .build(),
            )
        } finally {
            credential.fill('\u0000')
        }
    }

    suspend fun enqueueDecrypt(
        request: DecryptRequest,
        credential: CharArray?,
        displayName: String,
    ): String {
        val operationId = UUID.randomUUID().toString()
        try {
            val persistedRequest = request.copy(credentialReference = credential?.let { operationId })
            return enqueue(
                operationId,
                persistedRequest,
                credential,
                displayName,
                OneTimeWorkRequestBuilder<DecryptWorker>()
                    .setInputData(workDataOf(CryptWorker.INPUT_OPERATION_ID to operationId))
                    .build(),
            )
        } finally {
            credential?.fill('\u0000')
        }
    }

    private suspend fun enqueue(
        operationId: String,
        request: OperationRequest,
        credential: CharArray?,
        displayName: String,
        workRequest: OneTimeWorkRequest,
    ): String {
        request.validate()
        repository.createOperation(request, displayName, operationId)
        try {
            credential?.let { credentialStore.store(operationId, it) }
            if (repository.getOperation(operationId)?.state == OperationState.CANCELLED) {
                credentialStore.delete(operationId)
                return operationId
            }
            if (!repository.attachWorkId(operationId, workRequest.id.toString())) {
                if (repository.getOperation(operationId)?.state == OperationState.CANCELLED) {
                    credentialStore.delete(operationId)
                    return operationId
                }
                error("Unable to associate crypto work with its operation.")
            }
            enqueueWork(uniqueWorkName(operationId), workRequest)
        } catch (exception: Exception) {
            withContext(NonCancellable) {
                try {
                    credentialStore.delete(operationId)
                } catch (cleanupException: Exception) {
                    exception.addSuppressed(cleanupException)
                }
                repository.finishOperation(
                    operationId,
                    OperationState.FAILED,
                    failureCode = FAILURE_CODE_ENQUEUE,
                    failureSummary = exception.message ?: "Unable to schedule the crypto operation.",
                    failedItemsJson = gson.toJson(requestSources(request)),
                )
            }
            throw exception
        }
        return operationId
    }

    companion object {
        private const val UNIQUE_WORK_PREFIX = "crypto-operation-"
        private const val FAILURE_CODE_ENQUEUE = "crypto_enqueue_failed"
        private val gson = com.google.gson.Gson()
        private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val log = LoggerFactory.getLogger(CryptoOperationScheduler::class.java)

        @JvmStatic
        fun enqueueEncrypt(
            context: Context,
            request: EncryptRequest,
            credential: CharArray,
            displayName: String,
            callback: CryptoEnqueueCallback,
        ) {
            enqueueOperation(context, credential, callback) { scheduler ->
                scheduler.enqueueEncrypt(request, credential, displayName)
            }
        }

        @JvmStatic
        fun enqueueDecrypt(
            context: Context,
            request: DecryptRequest,
            credential: CharArray?,
            displayName: String,
            callback: CryptoEnqueueCallback,
        ) {
            enqueueOperation(context, credential, callback) { scheduler ->
                scheduler.enqueueDecrypt(request, credential, displayName)
            }
        }

        @JvmStatic
        fun uniqueWorkName(operationId: String): String = "$UNIQUE_WORK_PREFIX$operationId"

        private fun enqueueOperation(
            context: Context,
            credential: CharArray?,
            callback: CryptoEnqueueCallback,
            enqueue: suspend (CryptoOperationScheduler) -> Unit,
        ) {
            val applicationContext = context.applicationContext
            backgroundScope.launch {
                try {
                    val app = applicationContext as AppConfig
                    val workManager = WorkManager.getInstance(applicationContext)
                    enqueue(
                        CryptoOperationScheduler(
                            OperationRepository(app.operationDatabase),
                            OperationCredentialStoreFactory.create(applicationContext),
                        ) { name, workRequest ->
                            workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, workRequest)
                        },
                    )
                } catch (exception: Exception) {
                    log.error("Unable to enqueue crypto operation ({})", exception.javaClass.simpleName)
                    withContext(Dispatchers.Main) {
                        callback.onFailure(exception)
                    }
                } finally {
                    credential?.fill('\u0000')
                }
            }
        }

        private fun requestSources(request: OperationRequest) =
            when (request) {
                is EncryptRequest -> listOfNotNull(request.source)
                is DecryptRequest -> listOfNotNull(request.source)
                else -> emptyList()
            }
    }
}

fun interface CryptoEnqueueCallback {
    fun onFailure(exception: Exception)
}
