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
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.amaze.filemanager.R
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.OperationEntity
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.OperationType
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.disposables.Disposable
import io.reactivex.schedulers.Schedulers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class OperationReconciler
    @JvmOverloads
    constructor(
        context: Context,
        private val repository: OperationRepository =
            OperationRepository(
                (context.applicationContext as com.amaze.filemanager.application.AppConfig).operationDatabase,
            ),
    ) {
        private val applicationContext = context.applicationContext
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val mainHandler = Handler(Looper.getMainLooper())
        private val workInfoObservers =
            mutableMapOf<String, Pair<LiveData<List<WorkInfo>>, Observer<List<WorkInfo>>>>()

        private var subscription: Disposable? = null

        fun start() {
            runOnMainThread { startObserving() }
        }

        private fun startObserving() {
            if (subscription != null) return
            subscription =
                repository
                    .observeProcessOperations(0)
                    .subscribeOn(Schedulers.io())
                    .observeOn(AndroidSchedulers.mainThread())
                    .subscribe(
                        { operations ->
                            operations
                                .filter {
                                    it.state == OperationState.QUEUED ||
                                        it.state == OperationState.RUNNING ||
                                        it.state == OperationState.PAUSED_OR_STALLED
                                }.forEach { observeWorkInfo(it) }
                        },
                        { error ->
                            log.error("Unable to observe operations for WorkManager reconciliation", error)
                        },
                    )
        }

        fun stop() {
            runOnMainThread {
                subscription?.dispose()
                subscription = null
                workInfoObservers.values.forEach { (liveData, observer) ->
                    liveData.removeObserver(observer)
                }
                workInfoObservers.clear()
            }
        }

        private fun runOnMainThread(action: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action()
            } else {
                mainHandler.post(action)
            }
        }

        private fun removeObserver(workId: String) {
            workInfoObservers.remove(workId)?.let { (liveData, observer) ->
                liveData.removeObserver(observer)
            }
        }

        private fun observeWorkInfo(operation: OperationEntity) {
            val workId = operation.workId ?: return
            if (workInfoObservers.containsKey(workId)) return
            val uniqueName =
                when (operation.type) {
                    OperationType.COPY,
                    OperationType.MOVE,
                    -> "copy-operation-${operation.operationId}"
                    OperationType.ENCRYPT,
                    OperationType.DECRYPT,
                    -> "crypto-operation-${operation.operationId}"
                    OperationType.EXTRACT -> "extract-operation-${operation.operationId}"
                    OperationType.ZIP -> "zip-operation-${operation.operationId}"
                }
            val liveData =
                try {
                    WorkManager.getInstance(applicationContext)
                        .getWorkInfosForUniqueWorkLiveData(uniqueName)
                } catch (exception: IllegalStateException) {
                    log.warn("WorkManager is not initialized while reconciling operation {}", operation.operationId)
                    return
                }
            val observer =
                Observer<List<WorkInfo>> { workInfos ->
                    val workInfo =
                        workInfos.firstOrNull { it.id.toString() == workId }
                    if (workInfo == null) {
                        scope.launch {
                            try {
                                reconcileMissingQueuedOperation(
                                    operation.operationId,
                                    workId,
                                    System.currentTimeMillis(),
                                )
                            } catch (exception: CancellationException) {
                                throw exception
                            } catch (exception: Exception) {
                                log.error("Unable to reconcile missing queued operation {}", operation.operationId, exception)
                            }
                        }
                        return@Observer
                    }
                    if (!workInfo.state.isFinished) return@Observer
                    val registration = checkNotNull(workInfoObservers[workId])
                    liveData.removeObserver(registration.second)
                    scope.launch {
                        try {
                            reconcile(operation.operationId, workId)
                        } catch (exception: CancellationException) {
                            throw exception
                        } catch (exception: Exception) {
                            log.error("Unable to reconcile operation {}", operation.operationId, exception)
                        } finally {
                            withContext(Dispatchers.Main) {
                                if (workInfoObservers[workId] === registration) {
                                    removeObserver(workId)
                                }
                            }
                        }
                    }
                }
            workInfoObservers[workId] = liveData to observer
            liveData.observeForever(observer)
        }

        internal suspend fun reconcile(
            operationId: String,
            workId: String,
        ) {
            OperationExecutionGuard.withOperation(operationId) {
                val operation = repository.getOperation(operationId) ?: return@withOperation
                if (
                    operation.workId != workId ||
                    operation.state !in setOf(OperationState.RUNNING, OperationState.PAUSED_OR_STALLED)
                ) {
                    return@withOperation
                }
                val credentialsCleaned = cleanupCredentials(operation)
                val summary =
                    if (!credentialsCleaned) {
                        applicationContext.getString(R.string.operation_interrupted_credential_cleanup_failed)
                    } else {
                        applicationContext.getString(R.string.operation_interrupted)
                    }
                val failureCode = "${operation.type.name.lowercase()}_interrupted"
                if (
                    repository.finishOperation(
                        operationId,
                        OperationState.FAILED,
                        failureCode = failureCode,
                        failureSummary = summary,
                    )
                ) {
                    OperationNotificationController(applicationContext, operation).notifyFailure(summary)
                }
            }
        }

        internal suspend fun reconcileMissingQueuedOperation(
            operationId: String,
            workId: String,
            now: Long = System.currentTimeMillis(),
        ) {
            OperationExecutionGuard.withOperation(operationId) {
                val operation = repository.getOperation(operationId) ?: return@withOperation
                if (
                    operation.workId != workId ||
                    operation.state != OperationState.QUEUED ||
                    now - operation.updatedAt < MISSING_QUEUED_WORK_GRACE_MILLIS
                ) {
                    return@withOperation
                }
                val credentialsCleaned = cleanupCredentials(operation)
                val summary =
                    if (!credentialsCleaned) {
                        applicationContext.getString(R.string.operation_interrupted_credential_cleanup_failed)
                    } else {
                        applicationContext.getString(R.string.operation_interrupted)
                    }
                if (
                    repository.finishOperation(
                        operationId,
                        OperationState.FAILED,
                        failureCode = "${operation.type.name.lowercase()}_enqueue_interrupted",
                        failureSummary = summary,
                    )
                ) {
                    OperationNotificationController(applicationContext, operation).notifyFailure(summary)
                }
            }
        }

        private suspend fun cleanupCredentials(operation: OperationEntity): Boolean {
            if (
                operation.type != OperationType.ENCRYPT &&
                operation.type != OperationType.DECRYPT &&
                operation.type != OperationType.EXTRACT
            ) {
                return true
            }
            return try {
                withContext(NonCancellable) {
                    OperationCredentialStoreFactory.create(applicationContext).delete(operation.operationId)
                }
                true
            } catch (exception: Exception) {
                log.warn("Unable to remove interrupted operation credential {}", operation.operationId, exception)
                false
            }
        }

        companion object {
            internal const val MISSING_QUEUED_WORK_GRACE_MILLIS = 2 * 60 * 1000L

            private val log = LoggerFactory.getLogger(OperationReconciler::class.java)
        }
    }
