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
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.amaze.filemanager.filesystem.HybridFileParcelable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class CopyOperationScheduler(
    private val repository: OperationRepository,
    private val enqueueWork: suspend (String, OneTimeWorkRequest) -> Unit,
) {
    suspend fun enqueueCopy(
        request: CopyRequest,
        displayName: String,
    ): String {
        request.validate()
        require(request.sources.isNotEmpty()) { "Copy source details are required." }
        require(request.conflictSetting != ConflictSetting.ASK) {
            "Copy conflicts must be resolved before scheduling work."
        }
        val operationId = repository.createOperation(request, displayName)
        try {
            val workRequest =
                OneTimeWorkRequestBuilder<CopyWorker>()
                    .setInputData(workDataOf(CopyWorker.INPUT_OPERATION_ID to operationId))
                    .build()
            check(repository.attachWorkId(operationId, workRequest.id.toString())) {
                "Unable to associate copy work with its operation."
            }
            enqueueWork(uniqueWorkName(operationId), workRequest)
        } catch (exception: Exception) {
            repository.finishOperation(
                operationId,
                OperationState.FAILED,
                failureCode = FAILURE_CODE_ENQUEUE,
                failureSummary = exception.message ?: "Unable to schedule the file operation.",
                failedItemsJson = gson.toJson(request.sources),
            )
            throw exception
        }
        return operationId
    }

    companion object {
        private const val UNIQUE_WORK_PREFIX = "copy-operation-"
        private const val FAILURE_CODE_ENQUEUE = "copy_enqueue_failed"

        private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val log = LoggerFactory.getLogger(CopyOperationScheduler::class.java)
        private val gson = com.google.gson.Gson()

        @JvmStatic
        fun enqueueCopy(
            context: Context,
            request: CopyRequest,
            displayName: String,
            callback: CopyEnqueueCallback,
        ) {
            val applicationContext = context.applicationContext
            backgroundScope.launch {
                try {
                    val app = applicationContext as AppConfig
                    val workManager = WorkManager.getInstance(applicationContext)
                    val scheduler =
                        CopyOperationScheduler(
                            OperationRepository(app.operationDatabase),
                            { name, workRequest ->
                                workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, workRequest)
                            },
                        )
                    scheduler.enqueueCopy(request, displayName)
                } catch (exception: Exception) {
                    log.error("Unable to enqueue file operation ({})", exception.javaClass.simpleName)
                    withContext(Dispatchers.Main) {
                        callback.onFailure(exception)
                    }
                }
            }
        }

        @JvmStatic
        fun createRequest(
            context: Context,
            sources: List<HybridFileParcelable>,
            targetPath: String,
            move: Boolean,
            targetMode: OpenMode,
            rootExplorer: Boolean,
            conflictSetting: ConflictSetting,
        ): CopyRequest {
            val operationSources =
                sources.map { source ->
                    OperationSource(
                        path = source.path,
                        openMode = source.mode,
                        name = source.getName(context),
                        size = source.getSize(),
                        lastModified = source.lastModified(),
                        isDirectory = source.isDirectory,
                    )
                }
            return CopyRequest(
                sourcePaths = operationSources.map(OperationSource::path),
                targetPath = targetPath,
                move = move,
                openMode = targetMode,
                rootExplorer = rootExplorer,
                conflictSetting = conflictSetting,
                sources = operationSources,
            )
        }

        @JvmStatic
        fun enqueueFiles(
            context: Context,
            sources: List<HybridFileParcelable>,
            targetPath: String,
            move: Boolean,
            targetMode: OpenMode,
            rootExplorer: Boolean,
            callback: CopyEnqueueCallback,
        ) {
            val request =
                createRequest(
                    context,
                    sources,
                    targetPath,
                    move,
                    targetMode,
                    rootExplorer,
                    ConflictSetting.OVERWRITE,
                )
            val displayName =
                sources.firstOrNull()?.getName(context)
                    ?: context.getString(if (move) R.string.moving else R.string.copying)
            enqueueCopy(context, request, displayName, callback)
        }

        @JvmStatic
        fun uniqueWorkName(operationId: String): String = "$UNIQUE_WORK_PREFIX$operationId"
    }
}

fun interface CopyEnqueueCallback {
    fun onFailure(exception: Exception)
}
