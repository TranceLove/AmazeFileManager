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
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import com.amaze.filemanager.database.OperationDatabase
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.ZipRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class OperationProgressReportingTest {
    private lateinit var database: OperationDatabase
    private lateinit var repository: OperationRepository

    @Before
    fun setUp() {
        database =
            Room
                .inMemoryDatabaseBuilder(
                    ApplicationProvider.getApplicationContext<Context>(),
                    OperationDatabase::class.java,
                )
                .allowMainThreadQueries()
                .build()
        repository = OperationRepository(database, now = { 1_000L })
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun progressIsThrottledAndFinalUpdateIsAlwaysStored() =
        runBlocking {
            val operationId = createRunningOperation()
            val workProgress = mutableListOf<Data>()
            val notificationUpdater = RecordingNotificationUpdater()
            var elapsed = 0L
            var wallClock = 10_000L
            val reporter =
                WorkerOperationProgressReporter(
                    operationId = operationId,
                    repository = repository,
                    setWorkProgress = { workProgress += it },
                    notificationUpdater = notificationUpdater,
                    elapsedRealtime = { elapsed },
                    wallClockMillis = { wallClock++ },
                    watchdogScope = CoroutineScope(currentCoroutineContext()),
                )
            val firstProgress =
                OperationProgress(
                    itemsTotal = 1,
                    itemsCompleted = 0,
                    bytesTotal = 3_000,
                    bytesCompleted = 1_000,
                    currentItem = "archive.zip",
                )

            try {
                reporter.report(firstProgress)
                elapsed = 100
                reporter.report(firstProgress.copy(bytesCompleted = 2_000))
                elapsed = 1_000
                reporter.report(firstProgress.copy(bytesCompleted = 2_500))
                reporter.report(firstProgress.copy(bytesCompleted = 3_000), finalUpdate = true)

                assertEquals(3, workProgress.size)
                assertEquals(3_000L, workProgress.last().getLong(BYTES_COMPLETED_KEY, -1L))
                assertEquals(3, notificationUpdater.progress.size)
                assertEquals(3, database.operationDao().getProgressSamples(operationId).size)
                assertEquals(3_000L, database.operationDao().getOperation(operationId)?.bytesCompleted)
            } finally {
                reporter.stopMonitoring()
            }
        }

    @Test
    fun stalledAndResumedStatesUpdateTheRecordAndNotifier() =
        runBlocking {
            val operationId = createRunningOperation()
            val notificationUpdater = RecordingNotificationUpdater()
            val reporter =
                WorkerOperationProgressReporter(
                    operationId = operationId,
                    repository = repository,
                    setWorkProgress = {},
                    notificationUpdater = notificationUpdater,
                    elapsedRealtime = { 0L },
                    wallClockMillis = { 10_000L },
                    watchdogScope = CoroutineScope(currentCoroutineContext()),
                )

            try {
                reporter.markStalled()
                assertEquals(
                    OperationState.PAUSED_OR_STALLED,
                    database.operationDao().getOperation(operationId)?.state,
                )
                reporter.markResumed()
                assertEquals(
                    OperationState.RUNNING,
                    database.operationDao().getOperation(operationId)?.state,
                )
                assertEquals(1, notificationUpdater.stalledCount)
                assertEquals(1, notificationUpdater.resumedCount)
            } finally {
                reporter.stopMonitoring()
            }
        }

    @Test
    fun watchdogMarksOperationStalledAndResumesWhenProgressReturns() =
        runBlocking {
            val operationId = createRunningOperation()
            val notificationUpdater = RecordingNotificationUpdater()
            var elapsed = 0L
            val reporter =
                WorkerOperationProgressReporter(
                    operationId = operationId,
                    repository = repository,
                    setWorkProgress = {},
                    notificationUpdater = notificationUpdater,
                    elapsedRealtime = { elapsed },
                    wallClockMillis = { 10_000L + elapsed },
                    watchdogScope = CoroutineScope(currentCoroutineContext()),
                    stallTimeoutMillis = 300L,
                    watchdogPollMillis = 100L,
                )

            try {
                reporter.report(
                    OperationProgress(
                        itemsTotal = 1,
                        itemsCompleted = 0,
                        bytesTotal = 10,
                        bytesCompleted = 0,
                        currentItem = "archive.zip",
                    ),
                )
                elapsed = 300L
                withTimeout(5_000L) { notificationUpdater.stalled.await() }

                assertEquals(
                    OperationState.PAUSED_OR_STALLED,
                    database.operationDao().getOperation(operationId)?.state,
                )
                elapsed++
                reporter.report(
                    OperationProgress(
                        itemsTotal = 1,
                        itemsCompleted = 0,
                        bytesTotal = 10,
                        bytesCompleted = 1,
                        currentItem = "archive.zip",
                    ),
                    finalUpdate = true,
                )

                assertEquals(1, notificationUpdater.resumedCount)
                assertEquals(
                    OperationState.RUNNING,
                    database.operationDao().getOperation(operationId)?.state,
                )
                assertEquals(1, notificationUpdater.stalledCount)
                assertEquals(1, notificationUpdater.resumedCount)
            } finally {
                reporter.stopMonitoring()
            }
        }

    @Test
    fun cancellationCheckerCombinesWorkerAndPersistedCancellation() =
        runBlocking {
            val operationId = createRunningOperation()
            var workerStopped = false
            val checker =
                WorkerOperationCancellationChecker(
                    operationId = operationId,
                    repository = repository,
                    workerStopped = { workerStopped },
                )

            assertFalse(checker.isCancellationRequested())
            assertTrue(repository.requestCancellation(operationId))
            assertTrue(checker.isCancellationRequested())
            assertThrows(kotlin.coroutines.cancellation.CancellationException::class.java) {
                runBlocking { checker.throwIfCancellationRequested() }
            }

            workerStopped = true
            assertTrue(checker.isCancellationRequested())
        }

    private suspend fun createRunningOperation(): String {
        val operationId =
            repository.createOperation(
                ZipRequest(listOf("/source"), "/target/archive.zip"),
                "archive.zip",
            )
        val workId = java.util.UUID.randomUUID().toString()
        assertTrue(repository.attachWorkId(operationId, workId))
        assertTrue(repository.claimQueuedOperation(operationId, workId))
        return operationId
    }

    private class RecordingNotificationUpdater : OperationNotificationUpdater {
        val progress = mutableListOf<OperationProgress>()
        val stalled = CompletableDeferred<Unit>()
        var stalledCount = 0
        var resumedCount = 0

        override suspend fun updateProgress(progress: OperationProgress) {
            this.progress += progress
        }

        override suspend fun markStalled() {
            stalledCount++
            stalled.complete(Unit)
        }

        override suspend fun markResumed() {
            resumedCount++
        }
    }

    companion object {
        private const val BYTES_COMPLETED_KEY = "bytes_completed"
    }
}
