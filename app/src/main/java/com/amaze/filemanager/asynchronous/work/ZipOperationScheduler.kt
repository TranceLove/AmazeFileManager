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
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.ZipRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class ZipOperationScheduler(
    private val repository: OperationRepository,
    private val enqueueWork: suspend (String, OneTimeWorkRequest) -> Unit,
) {
    suspend fun enqueueZip(
        request: ZipRequest,
        displayName: String,
    ): String {
        request.validate()
        val operationId = repository.createOperation(request, displayName)
        try {
            val workRequest =
                OneTimeWorkRequestBuilder<ZipWorker>()
                    .setInputData(workDataOf(ZipWorker.INPUT_OPERATION_ID to operationId))
                    .build()
            check(repository.attachWorkId(operationId, workRequest.id.toString())) {
                "Unable to associate ZIP work with its operation."
            }
            enqueueWork(uniqueWorkName(operationId), workRequest)
        } catch (exception: Exception) {
            repository.finishOperation(
                operationId,
                OperationState.FAILED,
                failureCode = FAILURE_CODE_ENQUEUE,
                failureSummary = exception.message ?: "Unable to schedule the ZIP operation.",
            )
            throw exception
        }
        return operationId
    }

    companion object {
        private const val UNIQUE_WORK_PREFIX = "zip-operation-"
        private const val FAILURE_CODE_ENQUEUE = "zip_enqueue_failed"

        @JvmStatic
        fun enqueueZip(
            context: Context,
            request: ZipRequest,
            displayName: String,
            callback: ZipEnqueueCallback,
        ) {
            val applicationContext = context.applicationContext
            backgroundScope.launch {
                try {
                    val app = applicationContext as AppConfig
                    val workManager = WorkManager.getInstance(applicationContext)
                    val scheduler =
                        ZipOperationScheduler(
                            OperationRepository(app.operationDatabase),
                            { name, workRequest ->
                                workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, workRequest)
                            },
                        )
                    scheduler.enqueueZip(request, displayName)
                } catch (exception: Exception) {
                    log.error("Unable to enqueue ZIP operation ({})", exception.javaClass.simpleName)
                    withContext(Dispatchers.Main) {
                        callback.onFailure(exception)
                    }
                }
            }
        }

        @JvmStatic
        fun uniqueWorkName(operationId: String): String = "$UNIQUE_WORK_PREFIX$operationId"

        private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val log = LoggerFactory.getLogger(ZipOperationScheduler::class.java)
    }
}

fun interface ZipEnqueueCallback {
    fun onFailure(exception: Exception)
}
