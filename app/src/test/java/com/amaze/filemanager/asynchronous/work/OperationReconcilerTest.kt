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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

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

    class FailingOperationWorker(
        context: Context,
        parameters: WorkerParameters,
    ) : Worker(context, parameters) {
        override fun doWork(): ListenableWorker.Result = Result.failure()
    }
}
