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

package com.amaze.filemanager.database

import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.ExtractPasswordFailure
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationNotificationSequenceEntity
import com.amaze.filemanager.database.models.operations.OperationProgressSampleEntity
import com.amaze.filemanager.database.models.operations.OperationRequest
import com.amaze.filemanager.database.models.operations.OperationRequestEntity
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import com.amaze.filemanager.database.models.operations.ZipRequest
import com.google.gson.Gson
import com.google.gson.JsonParseException
import io.reactivex.Flowable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.Callable

class OperationRepository(
    private val database: OperationDatabase,
    private val now: () -> Long = System::currentTimeMillis,
    private val newOperationId: () -> String = { UUID.randomUUID().toString() },
) {
    private val operationDao = database.operationDao()
    private val gson = Gson()

    suspend fun createOperation(
        request: OperationRequest,
        displayName: String,
        operationId: String = newOperationId(),
        retryOfOperationId: String? = null,
    ): String =
        withContext(Dispatchers.IO) {
            request.validate()
            require(displayName.isNotBlank()) { "A display name is required." }
            require(retryOfOperationId == null || request is ExtractRequest) {
                "Only extraction operations can retry an archive password."
            }
            try {
                UUID.fromString(operationId)
            } catch (exception: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid operation ID.", exception)
            }
            val createdAt = now()
            val requestJson = gson.toJson(request)
            database.runInTransaction(
                Callable {
                    if (retryOfOperationId != null) {
                        check(
                            operationDao.updateExtractPasswordFailure(
                                retryOfOperationId,
                                ExtractPasswordFailure.REQUIRED,
                                ExtractPasswordFailure.retriedWith(operationId),
                                createdAt,
                            ) == 1,
                        ) { "The extraction password failure has already been handled." }
                    }
                    operationDao.initializeNotificationSequence(
                        OperationNotificationSequenceEntity(),
                    )
                    val nextId =
                        checkNotNull(
                            operationDao.getNextNotificationId(
                                OperationNotificationSequenceEntity.SINGLETON_ID,
                            ),
                        ) { "Notification ID sequence is missing." }
                    check(nextId < Int.MAX_VALUE) { "No notification IDs remain." }
                    check(
                        operationDao.advanceNotificationId(
                            OperationNotificationSequenceEntity.SINGLETON_ID,
                            nextId + 1,
                        ) == 1,
                    ) { "Unable to reserve a notification ID." }
                    operationDao.insertOperation(
                        OperationEntity(
                            operationId = operationId,
                            workId = null,
                            type = request.type,
                            state = OperationState.QUEUED,
                            createdAt = createdAt,
                            startedAt = null,
                            updatedAt = createdAt,
                            finishedAt = null,
                            displayName = displayName,
                            notificationId = nextId,
                            itemsTotal = null,
                            itemsCompleted = 0,
                            bytesTotal = null,
                            bytesCompleted = 0,
                            failureCode = null,
                            failureSummary = null,
                            failedItemsJson = null,
                            cancellationRequested = false,
                        ),
                    )
                    operationDao.insertRequest(OperationRequestEntity(operationId, requestJson))
                    nextId
                },
            )
            operationId
        }

    suspend fun dismissExtractPasswordFailure(operationId: String): Boolean =
        withContext(Dispatchers.IO) {
            operationDao.updateExtractPasswordFailure(
                operationId,
                ExtractPasswordFailure.REQUIRED,
                ExtractPasswordFailure.DISMISSED,
                now(),
            ) == 1
        }

    suspend fun restoreExtractPasswordFailure(
        operationId: String,
        retryOperationId: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            operationDao.updateExtractPasswordFailure(
                operationId,
                ExtractPasswordFailure.retriedWith(retryOperationId),
                ExtractPasswordFailure.REQUIRED,
                now(),
            ) == 1
        }

    suspend fun loadRequest(operationId: String): OperationRequest? =
        withContext(Dispatchers.IO) {
            val operation = operationDao.getOperation(operationId) ?: return@withContext null
            val request = operationDao.getRequest(operationId) ?: return@withContext null
            decodeRequest(operation.type, request.payloadJson)
        }

    suspend fun getOperation(operationId: String): OperationEntity? =
        withContext(Dispatchers.IO) {
            operationDao.getOperation(operationId)
        }

    suspend fun requestExtractCacheCleanup(operationId: String): Boolean =
        withContext(Dispatchers.IO) {
            database.runInTransaction(
                Callable {
                    fun markForCleanup(id: String): OperationEntity? {
                        val operation = operationDao.getOperation(id) ?: return null
                        val storedRequest = operationDao.getRequest(id) ?: return null
                        val request = decodeRequest(operation.type, storedRequest.payloadJson) as? ExtractRequest ?: return null
                        check(
                            operationDao.updateRequestPayload(
                                id,
                                gson.toJson(
                                    request.copy(
                                        deleteArchiveAfterCompletion = true,
                                        deleteOutputAfterCompletion = true,
                                    ),
                                ),
                            ) == 1,
                        ) { "Unable to request temporary extraction cleanup." }
                        return operation
                    }

                    var operation = markForCleanup(operationId) ?: return@Callable false
                    val visited = mutableSetOf(operationId)
                    while (true) {
                        val retryId = ExtractPasswordFailure.retryOperationId(operation.failureCode) ?: break
                        if (!visited.add(retryId)) break
                        operation = markForCleanup(retryId) ?: break
                    }
                    operation.state.isTerminal && operation.failureCode != ExtractPasswordFailure.REQUIRED
                },
            )
        }

    suspend fun isCancellationRequested(operationId: String): Boolean =
        withContext(Dispatchers.IO) {
            val operation =
                checkNotNull(operationDao.getOperation(operationId)) {
                    "Operation record is missing."
                }
            operation.cancellationRequested
        }

    suspend fun attachWorkId(
        operationId: String,
        workId: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            operationDao.attachWorkId(operationId, workId, now()) == 1
        }

    suspend fun claimQueuedOperation(
        operationId: String,
        workId: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            operationDao.claimQueuedOperation(operationId, workId, now()) == 1
        }

    suspend fun recordProgress(
        sample: OperationProgressSampleEntity,
        maxSamples: Int = MAX_PROGRESS_SAMPLES,
    ): Boolean =
        withContext(Dispatchers.IO) {
            require(maxSamples > 0) { "Progress sample limit must be positive." }
            database.runInTransaction(
                Callable {
                    if (
                        operationDao.updateProgress(
                            sample.operationId,
                            sample.itemsTotal,
                            sample.itemsCompleted,
                            sample.bytesTotal,
                            sample.bytesCompleted,
                            sample.sampledAt,
                        ) != 1
                    ) {
                        return@Callable false
                    }
                    operationDao.insertProgressSample(sample)
                    operationDao.pruneProgressSamples(sample.operationId, maxSamples)
                    true
                },
            )
        }

    suspend fun finishOperation(
        operationId: String,
        state: OperationState,
        failureCode: String? = null,
        failureSummary: String? = null,
        failedItemsJson: String? = null,
    ): Boolean =
        withContext(Dispatchers.IO) {
            require(state.isTerminal) { "Only terminal states can finish an operation." }
            val finishedAt = now()
            operationDao.finishOperation(
                operationId = operationId,
                state = state,
                now = finishedAt,
                finishedAt = finishedAt,
                failureCode = failureCode,
                failureSummary = failureSummary,
                failedItemsJson = failedItemsJson,
            ) == 1
        }

    suspend fun requestCancellation(operationId: String): Boolean =
        withContext(Dispatchers.IO) {
            operationDao.requestCancellation(operationId, now()) == 1
        }

    suspend fun markCancelled(operationId: String): Boolean =
        withContext(Dispatchers.IO) {
            operationDao.markCancelled(operationId, now()) == 1
        }

    suspend fun markStalled(operationId: String): Boolean =
        withContext(Dispatchers.IO) {
            operationDao.markStalled(operationId, now()) == 1
        }

    suspend fun markResumed(operationId: String): Boolean =
        withContext(Dispatchers.IO) {
            operationDao.markResumed(operationId, now()) == 1
        }

    fun observeProcessOperations(retentionCutoff: Long): Flowable<List<OperationEntity>> =
        operationDao.observeProcessOperations(retentionCutoff)

    fun observeProgressSamples(operationId: String): Flowable<List<OperationProgressSampleEntity>> =
        operationDao.observeProgressSamples(operationId)

    suspend fun pruneTerminalOperations(retentionCutoff: Long): Int =
        withContext(Dispatchers.IO) {
            operationDao.pruneTerminalOperations(retentionCutoff)
        }

    private fun decodeRequest(
        type: OperationType,
        payloadJson: String,
    ): OperationRequest =
        try {
            val request =
                when (type) {
                    OperationType.COPY,
                    OperationType.MOVE,
                    -> gson.fromJson(payloadJson, CopyRequest::class.java)
                    OperationType.ENCRYPT -> gson.fromJson(payloadJson, EncryptRequest::class.java)
                    OperationType.DECRYPT -> gson.fromJson(payloadJson, DecryptRequest::class.java)
                    OperationType.EXTRACT -> gson.fromJson(payloadJson, ExtractRequest::class.java)
                    OperationType.ZIP -> gson.fromJson(payloadJson, ZipRequest::class.java)
                }
                    ?: throw IllegalStateException("Stored operation request is empty.")
            check(request.type == type) { "Stored operation request type does not match." }
            request.also(OperationRequest::validate)
        } catch (exception: JsonParseException) {
            throw IllegalStateException("Stored operation request is invalid.", exception)
        }

    companion object {
        const val MAX_PROGRESS_SAMPLES = 300
    }
}
