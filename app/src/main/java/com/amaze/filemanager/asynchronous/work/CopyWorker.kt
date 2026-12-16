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
import com.amaze.filemanager.database.CryptHandler
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.explorer.EncryptedEntry
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import com.amaze.filemanager.filesystem.HybridFile
import com.amaze.filemanager.filesystem.HybridFileParcelable
import com.amaze.filemanager.filesystem.files.CryptUtil
import com.amaze.filemanager.filesystem.files.MediaConnectionUtils
import com.amaze.filemanager.ui.activities.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class CopyWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    private val application = applicationContext as AppConfig
    private val repository = OperationRepository(application.operationDatabase)

    override suspend fun doWork(): Result {
        val operationId = inputData.getString(INPUT_OPERATION_ID)
        if (operationId.isNullOrBlank()) {
            log.error("Copy work is missing its operation ID")
            return Result.failure()
        }
        return OperationExecutionGuard.withOperation(operationId) {
            runOperation(operationId)
        }
    }

    private suspend fun runOperation(operationId: String): Result {
        var notificationController: OperationNotificationController? = null
        var progressReporter: WorkerOperationProgressReporter? = null
        var request: CopyRequest? = null
        var claimed = false
        try {
            val operation =
                repository.getOperation(operationId)
                    ?: throw IllegalStateException("Copy operation record is missing.")
            check(operation.type == OperationType.COPY || operation.type == OperationType.MOVE) {
                "Operation is not a copy or move."
            }
            if (
                operation.workId == id.toString() &&
                operation.state in setOf(OperationState.RUNNING, OperationState.PAUSED_OR_STALLED)
            ) {
                val controller = OperationNotificationController(applicationContext, operation)
                notificationController = controller
                val interrupted =
                    if (operation.cancellationRequested) {
                        repository.markCancelled(operationId)
                        controller.cancelNotification()
                        Result.failure()
                    } else {
                        val summary = applicationContext.getString(R.string.operation_interrupted)
                        repository.finishOperation(
                            operationId,
                            OperationState.FAILED,
                            failureCode = FAILURE_CODE_INTERRUPTED,
                            failureSummary = summary,
                        )
                        controller.notifyFailure(summary)
                        Result.failure(workDataOf(OUTPUT_FAILURE_CODE to FAILURE_CODE_INTERRUPTED))
                    }
                return interrupted
            }
            val acquired =
                withContext(NonCancellable) {
                    repository.claimQueuedOperation(operationId, id.toString()).also { claimed = it }
                }
            if (!acquired) {
                log.warn("Copy operation {} could not be claimed by this work", operationId)
                return Result.failure()
            }
            currentCoroutineContext().ensureActive()
            request =
                repository.loadRequest(operationId) as? CopyRequest
                    ?: throw IllegalStateException("Stored copy request is missing or invalid.")
            check(operation.type == request.type) { "Operation is not a matching copy operation." }
            if (repository.isCancellationRequested(operationId)) {
                throw CancellationException("Copy operation was cancelled.")
            }

            val controller = OperationNotificationController(applicationContext, operation)
            notificationController = controller
            setForeground(controller.foregroundInfo())
            val reporter =
                WorkerOperationProgressReporter(
                    operationId = operationId,
                    repository = repository,
                    setWorkProgress = { setProgress(it) },
                    notificationUpdater = controller,
                    elapsedRealtime = android.os.SystemClock::elapsedRealtime,
                    wallClockMillis = System::currentTimeMillis,
                    watchdogScope = CoroutineScope(currentCoroutineContext()),
                )
            progressReporter = reporter

            val result =
                CopyOperationRunner(
                    context = applicationContext,
                    progressReporter = reporter,
                    cancellationChecker =
                        object : OperationCancellationChecker {
                            override suspend fun isCancellationRequested(): Boolean = repository.isCancellationRequested(operationId)

                            override suspend fun throwIfCancellationRequested() {
                                if (isCancellationRequested()) {
                                    throw CancellationException("Copy operation was cancelled.")
                                }
                            }
                        },
                    onLowMemory = {
                        AppConfig.toast(applicationContext, applicationContext.getString(R.string.copy_low_memory))
                    },
                ).run(request)

            if (result.failedSourcePaths.isNotEmpty()) {
                val failedSources =
                    request.sources.filter { it.path in result.failedSourcePaths }
                val summary = applicationContext.getString(R.string.some_files_failed_invalid_operation)
                val failedItemsJson = gson.toJson(failedSources)
                check(
                    repository.finishOperation(
                        operationId,
                        OperationState.FAILED,
                        failureCode = FAILURE_CODE_COPY,
                        failureSummary = summary,
                        failedItemsJson = failedItemsJson,
                    ),
                ) { "Unable to persist copy operation failure." }
                controller.notifyFailure(summary, failedSources)
            } else {
                check(
                    repository.finishOperation(operationId, OperationState.SUCCEEDED),
                ) { "Unable to persist copy operation success." }
                updateEncryptedEntries(request)
                controller.cancelNotification()
            }
            notifyTargetChanged(request)
            return if (result.failedSourcePaths.isEmpty()) Result.success() else Result.failure()
        } catch (exception: CancellationException) {
            if (claimed) {
                withContext(NonCancellable) {
                    repository.markCancelled(operationId)
                    notificationController?.cancelNotification()
                }
            }
            throw exception
        } catch (exception: Exception) {
            log.error("Copy operation {} failed ({})", operationId, exception.javaClass.simpleName)
            if (!claimed) return Result.failure()
            val summary = exception.message ?: "Unable to complete the file operation."
            val sources = request?.sources.orEmpty()
            repository.finishOperation(
                operationId,
                OperationState.FAILED,
                failureCode = FAILURE_CODE_COPY,
                failureSummary = summary,
                failedItemsJson = gson.toJson(sources),
            )
            notificationController?.notifyFailure(summary, sources)
            return Result.failure(workDataOf(OUTPUT_FAILURE_CODE to FAILURE_CODE_COPY))
        } finally {
            progressReporter?.stopMonitoring()
        }
    }

    private suspend fun updateEncryptedEntries(request: CopyRequest) {
        withContext(Dispatchers.IO) {
            for (source in request.sources) {
                val sourceFile =
                    HybridFileParcelable(
                        source.path,
                        null,
                        source.lastModified,
                        source.size,
                        source.isDirectory,
                    ).apply {
                        mode = source.openMode
                        name = source.name
                    }
                updateEncryptedEntry(sourceFile, request.targetPath, request)
            }
        }
    }

    private fun updateEncryptedEntry(
        source: HybridFileParcelable,
        targetDirectory: String,
        request: CopyRequest,
    ) {
        val name = source.getName(applicationContext)
        try {
            if (source.isDirectory && !name.endsWith(CryptUtil.CRYPT_EXTENSION)) {
                source.forEachChildrenFile(applicationContext, request.rootExplorer) { child ->
                    updateEncryptedEntry(child, "$targetDirectory/$name", request)
                }
                return
            }
            if (!name.endsWith(CryptUtil.CRYPT_EXTENSION)) return

            val oldEntry = CryptHandler.findEntry(source.path) ?: return
            val newEntry =
                EncryptedEntry().apply {
                    password = oldEntry.password
                    path = "$targetDirectory/$name"
                    if (request.move) id = oldEntry.id
                }
            if (request.move) {
                CryptHandler.updateEntry(oldEntry, newEntry)
            } else {
                CryptHandler.addEntry(newEntry)
            }
        } catch (exception: kotlinx.coroutines.CancellationException) {
            throw exception
        } catch (exception: Exception) {
            log.warn("Unable to update encrypted file metadata after copy", exception)
        }
    }

    private fun notifyTargetChanged(request: CopyRequest) {
        val targets =
            request.sources
                .map { source ->
                    HybridFile(
                        request.openMode,
                        request.targetPath,
                        source.name,
                        source.isDirectory,
                    )
                }.toTypedArray()
        MediaConnectionUtils.scanFiles(applicationContext, targets)
        applicationContext.sendBroadcast(
            Intent(MainActivity.KEY_INTENT_LOAD_LIST)
                .putExtra(MainActivity.KEY_INTENT_LOAD_LIST_FILE, request.targetPath)
                .setPackage(applicationContext.packageName),
        )
    }

    companion object {
        const val INPUT_OPERATION_ID = "operation_id"
        const val OUTPUT_FAILURE_CODE = "failure_code"
        private const val FAILURE_CODE_COPY = "copy_failed"
        private const val FAILURE_CODE_INTERRUPTED = "copy_interrupted"
        private val gson = com.google.gson.Gson()
        private val log = LoggerFactory.getLogger(CopyWorker::class.java)
    }
}
