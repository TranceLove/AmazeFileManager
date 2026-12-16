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
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import com.amaze.filemanager.database.models.operations.ZipRequest
import com.amaze.filemanager.filesystem.FileUtil
import com.amaze.filemanager.filesystem.HybridFileParcelable
import com.amaze.filemanager.filesystem.files.FileUtils
import com.amaze.filemanager.ui.activities.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class ZipWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    private val application = applicationContext as AppConfig
    private val repository = OperationRepository(application.operationDatabase)

    override suspend fun doWork(): Result {
        val operationId = inputData.getString(INPUT_OPERATION_ID)
        if (operationId.isNullOrBlank()) {
            log.error("ZIP work is missing its operation ID")
            return Result.failure()
        }
        return OperationExecutionGuard.withOperation(operationId) {
            runOperation(operationId)
        }
    }

    private suspend fun runOperation(operationId: String): Result {
        var notificationController: OperationNotificationController? = null
        var progressReporter: WorkerOperationProgressReporter? = null
        var claimed = false
        try {
            val operation =
                repository.getOperation(operationId)
                    ?: throw IllegalStateException("ZIP operation record is missing.")
            check(operation.type == OperationType.ZIP) { "Operation is not a ZIP operation." }
            if (
                operation.workId == id.toString() &&
                operation.state in setOf(OperationState.RUNNING, OperationState.PAUSED_OR_STALLED)
            ) {
                val controller = OperationNotificationController(applicationContext, operation)
                notificationController = controller
                if (operation.cancellationRequested) {
                    repository.markCancelled(operationId)
                    controller.cancelNotification()
                    return Result.failure()
                }
                val summary = applicationContext.getString(R.string.operation_interrupted)
                repository.finishOperation(
                    operationId,
                    OperationState.FAILED,
                    failureCode = FAILURE_CODE_INTERRUPTED,
                    failureSummary = summary,
                )
                controller.notifyFailure(summary)
                return Result.failure(workDataOf(OUTPUT_FAILURE_CODE to FAILURE_CODE_INTERRUPTED))
            }
            val acquired =
                withContext(NonCancellable) {
                    repository.claimQueuedOperation(operationId, id.toString()).also { claimed = it }
                }
            if (!acquired) {
                log.warn("ZIP operation {} could not be claimed by this work", operationId)
                return Result.failure()
            }
            currentCoroutineContext().ensureActive()
            val request =
                repository.loadRequest(operationId) as? ZipRequest
                    ?: throw IllegalStateException("Stored ZIP request is missing or invalid.")
            if (repository.isCancellationRequested(operationId)) {
                throw CancellationException("ZIP operation was cancelled.")
            }

            val controller = OperationNotificationController(applicationContext, operation)
            notificationController = controller
            setForeground(controller.foregroundInfo())

            return coroutineScope {
                val cancellationRequested = AtomicBoolean(false)
                val cancellationMonitor =
                    launch {
                        while (isActive) {
                            if (repository.isCancellationRequested(operationId)) {
                                cancellationRequested.set(true)
                                break
                            }
                            delay(CANCELLATION_POLL_MILLIS)
                        }
                    }
                val reporter =
                    WorkerOperationProgressReporter(
                        operationId = operationId,
                        repository = repository,
                        setWorkProgress = { setProgress(it) },
                        notificationUpdater = controller,
                        elapsedRealtime = SystemClock::elapsedRealtime,
                        wallClockMillis = System::currentTimeMillis,
                        watchdogScope = this,
                    )
                progressReporter = reporter

                try {
                    val sources =
                        request.sourcePaths.map { path ->
                            val source = File(path)
                            HybridFileParcelable(
                                path,
                                null,
                                source.lastModified(),
                                source.length(),
                                source.isDirectory,
                            )
                        }
                    val bytesTotal =
                        withContext(Dispatchers.IO) {
                            FileUtils.getTotalBytes(ArrayList(sources), applicationContext)
                        }
                    val runner =
                        ZipOperationRunner(
                            openOutputStream = { outputFile ->
                                FileUtil.getOutputStream(outputFile, applicationContext)
                            },
                            progressReporter = reporter,
                            cancellationChecker =
                                object : OperationCancellationChecker {
                                    override suspend fun isCancellationRequested(): Boolean {
                                        currentCoroutineContext().ensureActive()
                                        return cancellationRequested.get()
                                    }

                                    override suspend fun throwIfCancellationRequested() {
                                        if (isCancellationRequested()) {
                                            throw CancellationException("ZIP operation was cancelled.")
                                        }
                                    }
                                },
                            bytesTotal = bytesTotal,
                        )

                    withContext(Dispatchers.IO) {
                        runner.run(request, File(request.outputArchivePath))
                    }
                    check(
                        repository.finishOperation(
                            operationId,
                            OperationState.SUCCEEDED,
                        ),
                    ) { "Unable to persist ZIP operation success." }
                    try {
                        controller.cancelNotification()
                    } catch (_: RuntimeException) {
                        log.warn("Unable to clear ZIP progress notification for {}", operationId)
                    }
                    try {
                        applicationContext.sendBroadcast(
                            Intent(MainActivity.KEY_INTENT_LOAD_LIST)
                                .putExtra(MainActivity.KEY_INTENT_LOAD_LIST_FILE, request.outputArchivePath)
                                .setPackage(applicationContext.packageName),
                        )
                        applicationContext.sendBroadcast(
                            Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE)
                                .setData(android.net.Uri.fromFile(File(request.outputArchivePath))),
                        )
                    } catch (_: RuntimeException) {
                        log.warn("Unable to broadcast ZIP output update for {}", operationId)
                    }
                    Result.success()
                } finally {
                    cancellationMonitor.cancelAndJoin()
                    reporter.stopMonitoring()
                }
            }
        } catch (exception: CancellationException) {
            if (claimed) {
                withContext(NonCancellable) {
                    repository.markCancelled(operationId)
                    notificationController?.cancelNotification()
                }
            }
            throw exception
        } catch (exception: Exception) {
            log.error("ZIP operation {} failed ({})", operationId, exception.javaClass.simpleName)
            if (!claimed) return Result.failure()
            val failureSummary = exception.message ?: "Unable to create the ZIP archive."
            repository.finishOperation(
                operationId,
                OperationState.FAILED,
                failureCode = FAILURE_CODE_ZIP,
                failureSummary = failureSummary,
            )
            notificationController?.notifyFailure(failureSummary)
            progressReporter?.stopMonitoring()
            return Result.failure(workDataOf(OUTPUT_FAILURE_CODE to FAILURE_CODE_ZIP))
        }
    }

    companion object {
        const val INPUT_OPERATION_ID = "operation_id"
        const val OUTPUT_FAILURE_CODE = "failure_code"
        private const val FAILURE_CODE_ZIP = "zip_failed"
        private const val FAILURE_CODE_INTERRUPTED = "zip_interrupted"
        private const val CANCELLATION_POLL_MILLIS = 250L

        private val log = LoggerFactory.getLogger(ZipWorker::class.java)
    }
}
