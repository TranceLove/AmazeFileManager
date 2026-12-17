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
import android.os.Looper
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.amaze.filemanager.R
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.ZipRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class OperationReconcilerTest {
    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

    @Test
    fun terminalFailedWorkInfoFailsPersistedRunningOperationSafely(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val app = context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase)
            val operationId =
                repository.createOperation(
                    ZipRequest(listOf("/source"), "/output.zip"),
                    "output.zip",
                )
            val reconciler = OperationReconciler(context, repository)
            try {
                val work =
                    OneTimeWorkRequestBuilder<FailingOperationWorker>().build()
                assertTrue(repository.attachWorkId(operationId, work.id.toString()))
                assertTrue(repository.claimQueuedOperation(operationId, work.id.toString()))
                reconciler.start()
                workManagerTestRule.workManager
                    .enqueueUniqueWork(
                        "zip-operation-$operationId",
                        ExistingWorkPolicy.KEEP,
                        work,
                    ).result.get()

                val operation =
                    withTimeout(10_000L) {
                        while (true) {
                            val current = repository.getOperation(operationId)
                            if (current?.state == OperationState.FAILED) return@withTimeout current
                            shadowOf(Looper.getMainLooper()).idle()
                            delay(25)
                        }
                        error("Unreachable")
                    }
                assertEquals("zip_interrupted", operation.failureCode)
                assertEquals(context.getString(R.string.operation_interrupted), operation.failureSummary)
            } finally {
                reconciler.stop()
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(operationId),
                )
            }
        }

    @Test
    fun reconciliationWaitsForWorkerCleanupAndPreservesItsTerminalState(): Unit =
        runBlocking {
            val app = workManagerTestRule.context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase)
            val operationId = repository.createOperation(ZipRequest(listOf("/source"), "/output.zip"), "output.zip")
            val workId = UUID.randomUUID().toString()
            val reconciler = OperationReconciler(app, repository)
            try {
                assertTrue(repository.attachWorkId(operationId, workId))
                assertTrue(repository.claimQueuedOperation(operationId, workId))
                assertTrue(repository.requestCancellation(operationId))
                coroutineScope {
                    val workerStarted = CompletableDeferred<Unit>()
                    val finishCleanup = CompletableDeferred<Unit>()
                    val worker =
                        launch(Dispatchers.Default) {
                            OperationExecutionGuard.withOperation(operationId) {
                                workerStarted.complete(Unit)
                                finishCleanup.await()
                                assertTrue(repository.markCancelled(operationId))
                            }
                        }
                    try {
                        workerStarted.await()
                        val reconciliation =
                            async(Dispatchers.Default) { reconciler.reconcile(operationId, workId) }
                        assertNull(
                            withTimeoutOrNull(200) {
                                reconciliation.await()
                                true
                            },
                        )
                        assertEquals(OperationState.RUNNING, repository.getOperation(operationId)?.state)
                        finishCleanup.complete(Unit)
                        worker.join()
                        withTimeout(10_000) { reconciliation.await() }
                        assertEquals(OperationState.CANCELLED, repository.getOperation(operationId)?.state)
                    } finally {
                        finishCleanup.complete(Unit)
                    }
                }
            } finally {
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(operationId),
                )
            }
        }

    @Test
    fun interruptedCancellationFailsInsteadOfClaimingCleanupCompleted(): Unit =
        runBlocking {
            val app = workManagerTestRule.context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase)
            val operationId = repository.createOperation(ZipRequest(listOf("/source"), "/output.zip"), "output.zip")
            val workId = UUID.randomUUID().toString()
            try {
                assertTrue(repository.attachWorkId(operationId, workId))
                assertTrue(repository.claimQueuedOperation(operationId, workId))
                assertTrue(repository.requestCancellation(operationId))
                val reconciler = OperationReconciler(app, repository)
                reconciler.reconcile(operationId, UUID.randomUUID().toString())
                assertEquals(OperationState.RUNNING, repository.getOperation(operationId)?.state)
                reconciler.reconcile(operationId, workId)
                val operation = repository.getOperation(operationId)
                assertEquals(OperationState.FAILED, operation?.state)
                assertEquals("zip_interrupted", operation?.failureCode)
            } finally {
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(operationId),
                )
            }
        }

    @Test
    fun missingQueuedWorkFailsOnlyAfterGracePeriodAndForMatchingWorkId(): Unit =
        runBlocking {
            val app = workManagerTestRule.context.applicationContext as AppConfig
            val now = 1_000L
            val repository = OperationRepository(app.operationDatabase, now = { now })
            val operationId =
                repository.createOperation(
                    ZipRequest(listOf("/source"), "/output.zip"),
                    "output.zip",
                )
            val workId = UUID.randomUUID().toString()
            val reconciler = OperationReconciler(app, repository)
            try {
                assertTrue(repository.attachWorkId(operationId, workId))
                val gracePeriodEnds =
                    now + OperationReconciler.MISSING_QUEUED_WORK_GRACE_MILLIS

                reconciler.reconcileMissingQueuedOperation(operationId, UUID.randomUUID().toString(), gracePeriodEnds)
                assertEquals(OperationState.QUEUED, repository.getOperation(operationId)?.state)

                reconciler.reconcileMissingQueuedOperation(operationId, workId, gracePeriodEnds - 1)
                assertEquals(OperationState.QUEUED, repository.getOperation(operationId)?.state)

                reconciler.reconcileMissingQueuedOperation(operationId, workId, gracePeriodEnds)
                val operation = repository.getOperation(operationId)
                assertEquals(OperationState.FAILED, operation?.state)
                assertEquals("zip_enqueue_interrupted", operation?.failureCode)
            } finally {
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(operationId),
                )
            }
        }

    @Test
    fun startupReconciliationFailsStaleQueuedOperationMissingFromWorkManager(): Unit =
        runBlocking {
            val app = workManagerTestRule.context.applicationContext as AppConfig
            val repository = OperationRepository(app.operationDatabase, now = { 1_000L })
            val operationId =
                repository.createOperation(
                    ZipRequest(listOf("/source"), "/output.zip"),
                    "output.zip",
                )
            val workId = UUID.randomUUID().toString()
            val reconciler = OperationReconciler(app, repository)
            try {
                assertTrue(repository.attachWorkId(operationId, workId))
                reconciler.start()
                val operation =
                    withTimeout(10_000L) {
                        while (true) {
                            val current = repository.getOperation(operationId)
                            if (current?.state == OperationState.FAILED) return@withTimeout current
                            shadowOf(Looper.getMainLooper()).idle()
                            delay(25)
                        }
                        error("Unreachable")
                    }
                assertEquals("zip_enqueue_interrupted", operation.failureCode)
            } finally {
                reconciler.stop()
                app.operationDatabase.openHelper.writableDatabase.execSQL(
                    "DELETE FROM file_operations WHERE operation_id = ?",
                    arrayOf(operationId),
                )
            }
        }

    class FailingOperationWorker(
        context: Context,
        parameters: WorkerParameters,
    ) : Worker(context, parameters) {
        override fun doWork(): ListenableWorker.Result = Result.failure()
    }
}
