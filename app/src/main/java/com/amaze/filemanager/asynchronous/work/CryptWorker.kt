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
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.DecryptRequest
import com.amaze.filemanager.database.models.operations.EncryptRequest
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import com.amaze.filemanager.filesystem.HybridFile
import com.amaze.filemanager.filesystem.files.CryptUtil
import com.amaze.filemanager.filesystem.files.EncryptDecryptUtils
import com.amaze.filemanager.filesystem.files.MediaConnectionUtils
import com.amaze.filemanager.ui.activities.MainActivity
import com.amaze.filemanager.utils.AESCrypt
import com.amaze.filemanager.utils.security.KeystoreOperationCredentialStore
import com.amaze.filemanager.utils.security.OperationCredentialStore
import com.amaze.filemanager.utils.security.OperationCredentialUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

abstract class CryptWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    protected val application = applicationContext as AppConfig
    protected val repository = OperationRepository(application.operationDatabase)
    private val credentialStore = OperationCredentialStoreFactory.create(applicationContext)

    protected abstract val operationType: OperationType

    protected abstract suspend fun runCryptOperation(
        request: OperationRequest,
        credential: CharArray,
        progressReporter: OperationProgressReporter,
        operationId: String,
    ): CryptOperationResult

    override suspend fun doWork(): Result {
        val operationId = inputData.getString(INPUT_OPERATION_ID)
        if (operationId.isNullOrBlank()) {
            log.error("Crypto work is missing its operation ID")
            return Result.failure()
        }
        return OperationExecutionGuard.withOperation(operationId) {
            runOperation(operationId)
        }
    }

    private suspend fun runOperation(operationId: String): Result {
        var operation: OperationEntity? = null
        var request: OperationRequest? = null
        var controller: OperationNotificationController? = null
        var progressReporter: WorkerOperationProgressReporter? = null
        var credential: CharArray? = null
        var cryptResult: CryptOperationResult? = null
        var executionFailure: Exception? = null
        var wasCancelled = false
        var claimed = false

        try {
            operation =
                repository.getOperation(operationId)
                    ?: throw IllegalStateException("Crypto operation record is missing.")
            check(operation.type == operationType) { "Crypto operation type does not match its Worker." }
            if (
                operation.workId == id.toString() &&
                operation.state in setOf(OperationState.RUNNING, OperationState.PAUSED_OR_STALLED)
            ) {
                claimed = true
                val summary = applicationContext.getString(R.string.operation_interrupted)
                val controller = OperationNotificationController(applicationContext, operation)
                withContext(NonCancellable) {
                    if (operation.cancellationRequested) {
                        repository.markCancelled(operationId)
                        controller.cancelNotification()
                    } else {
                        repository.finishOperation(
                            operationId,
                            OperationState.FAILED,
                            failureCode =
                                if (operationType == OperationType.ENCRYPT) {
                                    FAILURE_CODE_INTERRUPTED_ENCRYPT
                                } else {
                                    FAILURE_CODE_INTERRUPTED_DECRYPT
                                },
                            failureSummary = summary,
                            failedItemsJson = gson.toJson(request?.sources().orEmpty()),
                        )
                        controller.notifyFailure(summary)
                    }
                }
                return if (operation.cancellationRequested) {
                    Result.failure()
                } else {
                    Result.failure(workDataOf(OUTPUT_FAILURE_CODE to FAILURE_CODE_INTERRUPTED))
                }
            }
            val acquired =
                withContext(NonCancellable) {
                    repository.claimQueuedOperation(operationId, id.toString()).also { claimed = it }
                }
            if (!acquired) {
                log.warn("Crypto operation {} could not be claimed by this work", operationId)
                return Result.failure()
            }
            currentCoroutineContext().ensureActive()
            request =
                repository.loadRequest(operationId)
                    ?: throw IllegalStateException("Stored crypto request is missing.")
            check(request.type == operationType) { "Crypto request type does not match its Worker." }
            request.validate()
            check(request.credentialReference() == null || request.credentialReference() == operationId) {
                "Stored crypto credential reference does not match its operation."
            }
            if (repository.isCancellationRequested(operationId)) {
                throw CancellationException("Crypto operation was cancelled before it started.")
            }

            val notificationController = OperationNotificationController(applicationContext, operation)
            controller = notificationController
            setForeground(notificationController.foregroundInfo())
            val reporter =
                WorkerOperationProgressReporter(
                    operationId = operationId,
                    repository = repository,
                    setWorkProgress = { setProgress(it) },
                    notificationUpdater = notificationController,
                    elapsedRealtime = android.os.SystemClock::elapsedRealtime,
                    wallClockMillis = System::currentTimeMillis,
                    watchdogScope = CoroutineScope(currentCoroutineContext()),
                )
            progressReporter = reporter

            credential = request.credentialReference()?.let { credentialStore.read(it) }
            if (requiresCredential(request) && credential == null) {
                throw OperationCredentialUnavailableException(
                    "The saved credential is unavailable. Re-enter it to retry this operation.",
                )
            }
            val workerCredential = credential ?: CharArray(0)
            try {
                cryptResult =
                    runCryptOperation(
                        request,
                        workerCredential,
                        reporter,
                        operationId,
                    )
            } finally {
                workerCredential.fill('\u0000')
            }
        } catch (exception: CancellationException) {
            wasCancelled = true
        } catch (exception: Exception) {
            executionFailure = exception
        } finally {
            credential?.fill('\u0000')
            if (claimed) {
                try {
                    withContext(NonCancellable) {
                        credentialStore.delete(operationId)
                    }
                } catch (exception: Exception) {
                    if (executionFailure == null) {
                        executionFailure = exception
                    } else {
                        executionFailure?.addSuppressed(exception)
                    }
                }
            }
            progressReporter?.stopMonitoring()
        }

        if (!claimed) {
            if (wasCancelled) throw CancellationException("Crypto work was cancelled before claiming its operation.")
            log.error("Unable to claim crypto operation {} ({})", operationId, executionFailure?.javaClass?.simpleName)
            return Result.failure()
        }

        if (wasCancelled && executionFailure == null) {
            withContext(NonCancellable) {
                repository.markCancelled(operationId)
                controller?.cancelNotification()
            }
            throw CancellationException("Crypto operation was cancelled.")
        }

        val failedPaths = cryptResult?.failedSourcePaths.orEmpty()
        val failedSources =
            request?.sources()
                .orEmpty()
                .filter { failedPaths.isEmpty() || it.path in failedPaths }
        val failureSummary =
            executionFailure?.let(::failureSummary)
                ?: if (failedPaths.isNotEmpty()) {
                    applicationContext.getString(
                        if (operationType == OperationType.ENCRYPT) {
                            R.string.crypt_encryption_fail
                        } else {
                            R.string.crypt_decryption_fail
                        },
                    )
                } else {
                    null
                }

        if (failureSummary != null) {
            val persistedFailure = failedSources.ifEmpty { request?.sources().orEmpty() }
            val failedItemsJson = gson.toJson(persistedFailure)
            check(
                repository.finishOperation(
                    operationId,
                    OperationState.FAILED,
                    failureCode = failureCode(executionFailure),
                    failureSummary = failureSummary,
                    failedItemsJson = failedItemsJson,
                ),
            ) { "Unable to persist crypto operation failure." }
            controller?.notifyFailure(failureSummary, persistedFailure)
            notifyTargetChanged(request)
            return Result.failure(workDataOf(OUTPUT_FAILURE_CODE to failureCode(executionFailure)))
        }

        check(repository.finishOperation(operationId, OperationState.SUCCEEDED)) {
            "Unable to persist crypto operation success."
        }
        controller?.cancelNotification()
        notifyTargetChanged(request)
        return Result.success()
    }

    private fun requiresCredential(request: OperationRequest): Boolean =
        request is EncryptRequest ||
            (request is DecryptRequest && request.sourcePath.endsWith(CryptUtil.AESCRYPT_EXTENSION))

    private fun failureSummary(exception: Exception): String =
        when (exception) {
            is OperationCredentialUnavailableException ->
                exception.message
                    ?: applicationContext.getString(R.string.crypt_decryption_fail)
            is AESCrypt.DecryptFailureException -> applicationContext.getString(R.string.crypt_decryption_fail_password)
            else ->
                applicationContext.getString(
                    if (operationType == OperationType.ENCRYPT) {
                        R.string.crypt_encryption_fail
                    } else {
                        R.string.crypt_decryption_fail
                    },
                )
        }

    private fun failureCode(exception: Exception?): String =
        when {
            exception is OperationCredentialUnavailableException -> FAILURE_CODE_CREDENTIAL
            operationType == OperationType.ENCRYPT -> FAILURE_CODE_ENCRYPT
            else -> FAILURE_CODE_DECRYPT
        }

    private fun notifyTargetChanged(request: OperationRequest?) {
        val target =
            when (request) {
                is EncryptRequest -> HybridFile(request.openMode, request.targetPath)
                is DecryptRequest -> HybridFile(request.openMode, request.targetPath)
                else -> return
            }
        MediaConnectionUtils.scanFiles(applicationContext, arrayOf(target))
        applicationContext.sendBroadcast(
            Intent(MainActivity.KEY_INTENT_LOAD_LIST)
                .putExtra(MainActivity.KEY_INTENT_LOAD_LIST_FILE, "")
                .setPackage(applicationContext.packageName),
        )
        if (operationType == OperationType.DECRYPT) {
            applicationContext.sendBroadcast(
                Intent(EncryptDecryptUtils.DECRYPT_BROADCAST).setPackage(applicationContext.packageName),
            )
        }
    }

    private fun OperationRequest.credentialReference(): String? =
        when (this) {
            is EncryptRequest -> credentialReference
            is DecryptRequest -> credentialReference
            else -> null
        }

    private fun OperationRequest.sources(): List<OperationSource> =
        when (this) {
            is EncryptRequest -> listOfNotNull(source)
            is DecryptRequest -> listOfNotNull(source)
            else -> emptyList()
        }

    companion object {
        const val INPUT_OPERATION_ID = "operation_id"
        const val OUTPUT_FAILURE_CODE = "failure_code"
        private const val FAILURE_CODE_CREDENTIAL = "credential_unavailable"
        private const val FAILURE_CODE_ENCRYPT = "encrypt_failed"
        private const val FAILURE_CODE_DECRYPT = "decrypt_failed"
        private const val FAILURE_CODE_INTERRUPTED = "crypto_interrupted"
        private const val FAILURE_CODE_INTERRUPTED_ENCRYPT = "encrypt_interrupted"
        private const val FAILURE_CODE_INTERRUPTED_DECRYPT = "decrypt_interrupted"
        private val gson = com.google.gson.Gson()
        private val log = LoggerFactory.getLogger(CryptWorker::class.java)
    }
}

internal object OperationCredentialStoreFactory {
    @Volatile
    var factory: (Context) -> OperationCredentialStore = { KeystoreOperationCredentialStore(it) }

    fun create(context: Context): OperationCredentialStore = factory(context)
}
