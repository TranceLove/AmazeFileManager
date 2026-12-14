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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.WorkManager
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.UUID

class OperationCancellationReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != ACTION_CANCEL_OPERATION) return
        val operationId = intent.getStringExtra(EXTRA_OPERATION_ID)
        if (operationId.isNullOrBlank()) {
            log.warn("Operation cancellation notification did not include an operation ID")
            return
        }

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as AppConfig
                val repository = OperationRepository(app.operationDatabase)
                val operation = repository.getOperation(operationId)
                if (operation == null) {
                    log.warn("Cannot cancel missing operation {}", operationId)
                    return@launch
                }
                if (!repository.requestCancellation(operationId)) return@launch
                val cancelledOperation = repository.getOperation(operationId)
                if (
                    cancelledOperation?.state == OperationState.CANCELLED &&
                    cancelledOperation.type in setOf(OperationType.ENCRYPT, OperationType.DECRYPT, OperationType.EXTRACT)
                ) {
                    try {
                        OperationCredentialStoreFactory.create(context.applicationContext).delete(operationId)
                    } catch (exception: IllegalStateException) {
                        log.error("Unable to remove the cancelled operation credential", exception)
                    } catch (exception: SecurityException) {
                        log.error("Unable to remove the cancelled operation credential", exception)
                    }
                }
                operation.workId?.let { workId ->
                    try {
                        WorkManager.getInstance(context).cancelWorkById(UUID.fromString(workId))
                    } catch (exception: IllegalArgumentException) {
                        log.error("Operation {} has an invalid WorkManager ID", operationId, exception)
                    } catch (exception: IllegalStateException) {
                        log.error("Unable to cancel operation {}", operationId, exception)
                    }
                }
            } catch (exception: IllegalStateException) {
                log.error("Unable to persist operation cancellation", exception)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_CANCEL_OPERATION = "com.amaze.filemanager.action.CANCEL_OPERATION"
        const val EXTRA_OPERATION_ID = "operation_id"

        private val log = LoggerFactory.getLogger(OperationCancellationReceiver::class.java)
    }
}
