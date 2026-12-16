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
import androidx.work.await
import androidx.work.workDataOf
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.utils.security.OperationCredentialStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.UUID

class ExtractOperationScheduler(
    private val repository: OperationRepository,
    private val credentialStore: OperationCredentialStore,
    private val enqueueWork: suspend (String, OneTimeWorkRequest) -> Unit,
) {
    suspend fun retry(
        failedOperationId: String,
        credential: CharArray,
    ): String {
        try {
            require(credential.isNotEmpty()) { "An archive password is required." }
            val operation =
                requireNotNull(repository.getOperation(failedOperationId)) {
                    "The failed extraction operation is unavailable."
                }
            require(
                operation.state == OperationState.FAILED &&
                    operation.failureCode == ExtractWorker.FAILURE_CODE_PASSWORD,
            ) {
                "The operation is not awaiting an archive password."
            }
            val request =
                repository.loadRequest(failedOperationId) as? ExtractRequest
                    ?: error("The failed extraction request is unavailable.")
            return enqueue(request, credential, operation.displayName, failedOperationId)
        } finally {
            credential.fill('\u0000')
        }
    }

    suspend fun enqueue(
        request: ExtractRequest,
        credential: CharArray?,
        displayName: String,
    ): String = enqueue(request, credential, displayName, null)

    private suspend fun enqueue(
        request: ExtractRequest,
        credential: CharArray?,
        displayName: String,
        retryOfOperationId: String?,
    ): String {
        val operationId = UUID.randomUUID().toString()
        try {
            currentCoroutineContext().ensureActive()
            return withContext(NonCancellable) {
                val storedRequest =
                    request.copy(
                        credentialReference = credential?.let { operationId },
                        retryingAfterPasswordFailure = retryOfOperationId != null,
                    )
                storedRequest.validate()
                repository.createOperation(storedRequest, displayName, operationId, retryOfOperationId)
                try {
                    if (credential != null) credentialStore.store(operationId, credential)
                    if (repository.getOperation(operationId)?.state == OperationState.CANCELLED) {
                        credentialStore.delete(operationId)
                        return@withContext operationId
                    }
                    val work =
                        OneTimeWorkRequestBuilder<ExtractWorker>()
                            .setInputData(workDataOf(ExtractWorker.INPUT_OPERATION_ID to operationId))
                            .build()
                    if (!repository.attachWorkId(operationId, work.id.toString())) {
                        if (repository.getOperation(operationId)?.state == OperationState.CANCELLED) {
                            credentialStore.delete(operationId)
                            return@withContext operationId
                        }
                        error("Unable to associate extraction work with its operation.")
                    }
                    enqueueWork(uniqueWorkName(operationId), work)
                } catch (exception: Exception) {
                    try {
                        credentialStore.delete(operationId)
                    } catch (cleanupException: Exception) {
                        exception.addSuppressed(cleanupException)
                    }
                    val markedFailed =
                        repository.finishOperation(
                            operationId,
                            OperationState.FAILED,
                            failureCode = FAILURE_CODE_ENQUEUE,
                            failureSummary = "Unable to schedule archive extraction.",
                        )
                    if (retryOfOperationId != null && markedFailed) {
                        try {
                            check(repository.restoreExtractPasswordFailure(retryOfOperationId, operationId)) {
                                "Unable to restore the extraction password prompt."
                            }
                        } catch (restoreException: Exception) {
                            exception.addSuppressed(restoreException)
                        }
                    }
                    throw exception
                }
                operationId
            }
        } finally {
            credential?.fill('\u0000')
        }
    }

    companion object {
        private const val FAILURE_CODE_ENQUEUE = "extract_enqueue_failed"

        fun create(context: Context): ExtractOperationScheduler {
            val applicationContext = context.applicationContext
            val app = applicationContext as AppConfig
            val workManager = WorkManager.getInstance(applicationContext)
            return ExtractOperationScheduler(
                OperationRepository(app.operationDatabase),
                OperationCredentialStoreFactory.create(applicationContext),
            ) { name, work ->
                workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, work).await()
            }
        }

        fun uniqueWorkName(operationId: String): String = "extract-operation-$operationId"
    }
}
