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

import androidx.work.Data
import androidx.work.workDataOf
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.OperationProgressSampleEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class OperationProgress(
    val itemsTotal: Long?,
    val itemsCompleted: Long,
    val bytesTotal: Long?,
    val bytesCompleted: Long,
    val currentItem: String?,
) {
    init {
        require(itemsCompleted >= 0) { "Completed item count must not be negative." }
        require(bytesCompleted >= 0) { "Completed byte count must not be negative." }
        require(itemsTotal == null || itemsTotal >= 0) { "Total item count must not be negative." }
        require(bytesTotal == null || bytesTotal >= 0) { "Total byte count must not be negative." }
    }
}

interface OperationProgressReporter {
    suspend fun report(
        progress: OperationProgress,
        finalUpdate: Boolean = false,
    )

    suspend fun markStalled()

    suspend fun markResumed()

    fun stopMonitoring()
}

interface OperationNotificationUpdater {
    suspend fun updateProgress(progress: OperationProgress)

    suspend fun markStalled()

    suspend fun markResumed()
}

interface OperationCancellationChecker {
    suspend fun isCancellationRequested(): Boolean

    suspend fun throwIfCancellationRequested()
}

class WorkerOperationProgressReporter(
    private val operationId: String,
    private val repository: OperationRepository,
    private val setWorkProgress: suspend (Data) -> Unit,
    private val notificationUpdater: OperationNotificationUpdater,
    private val elapsedRealtime: () -> Long,
    private val wallClockMillis: () -> Long,
    watchdogScope: CoroutineScope,
    stallTimeoutMillis: Long = STALL_TIMEOUT_MILLIS,
    watchdogPollMillis: Long = WATCHDOG_POLL_MILLIS,
) : OperationProgressReporter {
    private var lastReportElapsed: Long? = null
    private val progressWatchdog =
        OperationProgressWatchdog(
            scope = watchdogScope,
            elapsedRealtime = elapsedRealtime,
            stallTimeoutMillis = stallTimeoutMillis,
            pollIntervalMillis = watchdogPollMillis,
            onStalled = { updateStalledState(stalled = true) },
            onResumed = { updateStalledState(stalled = false) },
        )

    override suspend fun report(
        progress: OperationProgress,
        finalUpdate: Boolean,
    ) {
        val nowElapsed = elapsedRealtime()
        val previousReport = lastReportElapsed
        if (!finalUpdate && previousReport != null && nowElapsed - previousReport < REPORT_INTERVAL_MILLIS) {
            return
        }

        progressWatchdog.recordProgress()
        val sampledAt = wallClockMillis()
        val recorded =
            repository.recordProgress(
                OperationProgressSampleEntity(
                    operationId = operationId,
                    sampledAt = sampledAt,
                    itemsTotal = progress.itemsTotal,
                    itemsCompleted = progress.itemsCompleted,
                    bytesTotal = progress.bytesTotal,
                    bytesCompleted = progress.bytesCompleted,
                    currentItem = progress.currentItem,
                ),
            )
        check(recorded) { "Unable to update progress for a non-running operation." }

        setWorkProgress(progress.toWorkData())
        notificationUpdater.updateProgress(progress)
        lastReportElapsed = nowElapsed
    }

    override suspend fun markStalled() {
        progressWatchdog.markStalled()
    }

    override suspend fun markResumed() {
        progressWatchdog.markResumed()
    }

    override fun stopMonitoring() {
        progressWatchdog.stop()
    }

    private suspend fun updateStalledState(stalled: Boolean) {
        val updated =
            if (stalled) {
                repository.markStalled(operationId)
            } else {
                repository.markResumed(operationId)
            }
        if (updated) {
            if (stalled) {
                notificationUpdater.markStalled()
            } else {
                notificationUpdater.markResumed()
            }
        }
    }

    private fun OperationProgress.toWorkData(): Data =
        workDataOf(
            ITEMS_TOTAL_KEY to (itemsTotal ?: UNKNOWN_TOTAL),
            ITEMS_COMPLETED_KEY to itemsCompleted,
            BYTES_TOTAL_KEY to (bytesTotal ?: UNKNOWN_TOTAL),
            BYTES_COMPLETED_KEY to bytesCompleted,
            CURRENT_ITEM_KEY to (currentItem ?: ""),
        )

    companion object {
        private const val STALL_TIMEOUT_MILLIS = 6_000L
        private const val WATCHDOG_POLL_MILLIS = 1_000L
        private const val REPORT_INTERVAL_MILLIS = 1_000L
        private const val UNKNOWN_TOTAL = -1L
        private const val ITEMS_TOTAL_KEY = "items_total"
        private const val ITEMS_COMPLETED_KEY = "items_completed"
        private const val BYTES_TOTAL_KEY = "bytes_total"
        private const val BYTES_COMPLETED_KEY = "bytes_completed"
        private const val CURRENT_ITEM_KEY = "current_item"
    }
}

private class OperationProgressWatchdog(
    scope: CoroutineScope,
    private val elapsedRealtime: () -> Long,
    private val stallTimeoutMillis: Long,
    private val pollIntervalMillis: Long,
    private val onStalled: suspend () -> Unit,
    private val onResumed: suspend () -> Unit,
) {
    private val mutex = Mutex()
    private var lastProgressAt: Long? = null
    private var stalled = false
    private val monitorJob: Job

    init {
        require(stallTimeoutMillis > 0) { "Stall timeout must be positive." }
        require(pollIntervalMillis > 0) { "Watchdog poll interval must be positive." }
        monitorJob =
            scope.launch {
                while (isActive) {
                    delay(pollIntervalMillis)
                    checkForStall()
                }
            }
    }

    fun stop() {
        monitorJob.cancel()
    }

    suspend fun recordProgress() {
        mutex.withLock {
            lastProgressAt = elapsedRealtime()
            if (stalled) {
                stalled = false
                onResumed()
            }
        }
    }

    suspend fun markStalled() {
        mutex.withLock {
            transitionToStalled()
        }
    }

    suspend fun markResumed() {
        mutex.withLock {
            transitionToResumed()
        }
    }

    private suspend fun checkForStall() {
        mutex.withLock {
            val lastProgress = lastProgressAt ?: return
            if (!stalled && elapsedRealtime() - lastProgress >= stallTimeoutMillis) {
                transitionToStalled()
            }
        }
    }

    private suspend fun transitionToStalled() {
        if (!stalled) {
            stalled = true
            onStalled()
        }
    }

    private suspend fun transitionToResumed() {
        if (stalled) {
            stalled = false
            onResumed()
        }
    }
}

class WorkerOperationCancellationChecker(
    private val operationId: String,
    private val repository: OperationRepository,
    private val workerStopped: () -> Boolean,
) : OperationCancellationChecker {
    override suspend fun isCancellationRequested(): Boolean = workerStopped() || repository.isCancellationRequested(operationId)

    override suspend fun throwIfCancellationRequested() {
        if (isCancellationRequested()) {
            throw CancellationException("Operation cancellation was requested.")
        }
    }
}
