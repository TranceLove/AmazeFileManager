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
import com.amaze.filemanager.database.models.operations.ExtractPasswordFailure
import com.amaze.filemanager.database.models.operations.ExtractRequest
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import com.amaze.filemanager.filesystem.compressed.extractcontents.Extractor
import com.amaze.filemanager.ui.activities.MainActivity
import com.amaze.filemanager.utils.security.OperationCredentialUnavailableException
import com.github.junrar.exception.UnsupportedRarVersionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.PasswordRequiredException
import org.slf4j.LoggerFactory

class ExtractWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    private val repository = OperationRepository((applicationContext as AppConfig).operationDatabase)
    private val credentialStore = OperationCredentialStoreFactory.create(applicationContext)

    override suspend fun doWork(): Result {
        val operationId = inputData.getString(INPUT_OPERATION_ID)
        if (operationId.isNullOrBlank()) {
            log.error("Extraction work is missing its operation ID")
            return Result.failure()
        }
        // WorkManager may start a replacement before the previous attempt finishes cleanup.
        return OperationExecutionGuard.withOperation(operationId) {
            runOperation(operationId)
        }
    }

    private suspend fun runOperation(operationId: String): Result {
        var claimed = false
        var credential: CharArray? = null
        var controller: OperationNotificationController? = null
        var reporter: WorkerOperationProgressReporter? = null
        var request: ExtractRequest? = null
        var failure: Exception? = null
        var cancelled = false
        try {
            val operation =
                repository.getOperation(operationId)
                    ?: throw IllegalStateException("Extraction operation record is missing.")
            check(operation.type == OperationType.EXTRACT) { "Operation is not an extraction." }
            if (operation.state.isTerminal) return Result.failure()
            if (
                operation.workId == id.toString() &&
                operation.state in setOf(OperationState.RUNNING, OperationState.PAUSED_OR_STALLED)
            ) {
                claimed = true
                controller = OperationNotificationController(applicationContext, operation)
                throw InterruptedExtractionException()
            }
            val acquired =
                withContext(NonCancellable) {
                    repository.claimQueuedOperation(operationId, id.toString()).also { claimed = it }
                }
            check(acquired) {
                "Extraction operation could not be claimed by this work."
            }
            currentCoroutineContext().ensureActive()
            request =
                repository.loadRequest(operationId) as? ExtractRequest
                    ?: throw IllegalStateException("Stored extraction request is missing or invalid.")
            request.validate()
            check(request.credentialReference == null || request.credentialReference == operationId) {
                "Extraction credential reference does not match its operation."
            }
            val notification = OperationNotificationController(applicationContext, operation)
            controller = notification
            setForeground(notification.foregroundInfo())
            if (request.credentialReference != null) {
                credential =
                    credentialStore.read(operationId)
                        ?: throw OperationCredentialUnavailableException(
                            "The saved credential is unavailable. Re-enter it to retry this operation.",
                        )
            }
            val progress =
                WorkerOperationProgressReporter(
                    operationId = operationId,
                    repository = repository,
                    setWorkProgress = { setProgress(it) },
                    notificationUpdater = notification,
                    elapsedRealtime = SystemClock::elapsedRealtime,
                    wallClockMillis = System::currentTimeMillis,
                    watchdogScope = CoroutineScope(currentCoroutineContext()),
                )
            reporter = progress
            val result =
                ExtractOperationRunner(
                    applicationContext,
                    progress,
                    WorkerOperationCancellationChecker(operationId, repository) { isStopped },
                ).run(request, credential)
                    ?: throw IllegalStateException("Archive type is not supported.")
            if (result.invalidArchiveEntries.isNotEmpty()) {
                throw InvalidArchiveEntriesException()
            }
        } catch (exception: CancellationException) {
            cancelled = true
        } catch (exception: Exception) {
            failure = exception
            log.error("Extraction failed ({})", exception.javaClass.simpleName)
        } finally {
            reporter?.stopMonitoring()
            credential?.fill('\u0000')
            if (claimed) {
                try {
                    withContext(NonCancellable) { credentialStore.delete(operationId) }
                } catch (exception: Exception) {
                    if (failure is InterruptedExtractionException) {
                        failure = InterruptedExtractionCredentialCleanupException(exception)
                    } else if (failure == null) {
                        failure = exception
                    } else {
                        failure?.addSuppressed(exception)
                    }
                }
            }
        }
        return withContext(NonCancellable) {
            if (!claimed) return@withContext Result.failure()
            if (cancelled && failure == null) {
                repository.markCancelled(operationId)
                controller?.cancelNotification()
                deleteCachedExtraction(operationId)
                return@withContext Result.failure()
            }
            val error = failure
            if (error != null) {
                val passwordRequired =
                    error is PasswordRequiredException ||
                        (
                            error is SevenZipPasswordOrCorruptionException &&
                                request?.retryingAfterPasswordFailure == true
                        )
                val code =
                    if (passwordRequired) {
                        FAILURE_CODE_PASSWORD
                    } else if (error is InterruptedExtractionException || error is InterruptedExtractionCredentialCleanupException) {
                        FAILURE_CODE_INTERRUPTED
                    } else {
                        FAILURE_CODE_EXTRACT
                    }
                val summary = failureSummary(error, request, passwordRequired)
                check(repository.finishOperation(operationId, OperationState.FAILED, code, summary)) {
                    "Unable to persist extraction failure."
                }
                controller?.notifyFailure(summary)
                if (!passwordRequired) deleteCachedExtraction(operationId)
                return@withContext Result.failure(workDataOf(OUTPUT_FAILURE_CODE to code))
            }
            check(repository.finishOperation(operationId, OperationState.SUCCEEDED)) {
                "Unable to persist extraction success."
            }
            controller?.cancelNotification()
            deleteCachedExtraction(operationId)
            applicationContext.sendBroadcast(
                Intent(MainActivity.KEY_INTENT_LOAD_LIST)
                    .putExtra(MainActivity.KEY_INTENT_LOAD_LIST_FILE, request?.outputDirectory)
                    .setPackage(applicationContext.packageName),
            )
            Result.success()
        }
    }

    private fun failureSummary(
        error: Exception,
        request: ExtractRequest?,
        passwordRequired: Boolean,
    ): String {
        val context = applicationContext
        val archivePath = request?.archivePath
        return when {
            error is InterruptedExtractionCredentialCleanupException ->
                context.getString(R.string.operation_interrupted_credential_cleanup_failed)
            error is InterruptedExtractionException -> context.getString(R.string.operation_interrupted)
            passwordRequired -> context.getString(R.string.archive_password_prompt)
            error is InvalidArchiveEntriesException -> context.getString(R.string.multiple_invalid_archive_entries)
            error is Extractor.EmptyArchiveNotice && archivePath != null ->
                context.getString(R.string.error_empty_archive, archivePath)
            error is Extractor.BadArchiveNotice && archivePath != null ->
                if (error.cause?.message.isNullOrEmpty()) {
                    context.getString(R.string.error_bad_archive_without_info, archivePath)
                } else {
                    context.getString(R.string.error_bad_archive_with_info, archivePath, error.message)
                }
            archivePath != null &&
                generateSequence<Throwable>(error) { current -> current.cause?.takeUnless { it === current } }
                    .any { it is UnsupportedRarVersionException } ->
                context.getString(R.string.error_unsupported_rar_version, archivePath)
            error is Extractor.OutputFileException ->
                error.message ?: context.getString(R.string.error_cant_decompress_that_file)
            else -> context.getString(R.string.error_cant_decompress_that_file)
        }
    }

    private suspend fun deleteCachedExtraction(operationId: String) {
        val request = repository.loadRequest(operationId) as? ExtractRequest ?: return
        if (request.deleteArchiveAfterCompletion) {
            val archive = java.io.File(request.archivePath)
            if (archive.exists() && !archive.delete()) {
                log.warn("Unable to remove temporary extraction archive")
            }
        }
        if (request.deleteOutputAfterCompletion) {
            val output = java.io.File(request.outputDirectory)
            if (output.exists() && !output.deleteRecursively()) {
                log.warn("Unable to remove temporary extraction output")
            }
        }
    }

    private class InvalidArchiveEntriesException : IllegalStateException()

    private class InterruptedExtractionException : IllegalStateException()

    private class InterruptedExtractionCredentialCleanupException(cause: Exception) : IllegalStateException(cause)

    companion object {
        const val INPUT_OPERATION_ID = "operation_id"
        const val OUTPUT_FAILURE_CODE = "failure_code"
        const val FAILURE_CODE_PASSWORD = ExtractPasswordFailure.REQUIRED
        const val FAILURE_CODE_INTERRUPTED = "extract_interrupted"
        private const val FAILURE_CODE_EXTRACT = "extract_failed"
        private val log = LoggerFactory.getLogger(ExtractWorker::class.java)
    }
}
