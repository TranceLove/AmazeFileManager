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
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationDatabase
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.ZipRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class ZipOperationSchedulerTest {
    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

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
        repository =
            OperationRepository(
                database,
                newOperationId = { TEST_OPERATION_ID },
            )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun enqueuePersistsOperationAndAssociatesUniqueWork(): Unit =
        runBlocking {
            var enqueuedName: String? = null
            var enqueuedWork: OneTimeWorkRequest? = null
            val scheduler =
                ZipOperationScheduler(repository) { name, work ->
                    enqueuedName = name
                    enqueuedWork = work
                }
            val request = ZipRequest(listOf("/source.txt"), "/destination.zip")

            val operationId = scheduler.enqueueZip(request, "destination.zip")

            val operation = repository.getOperation(operationId)
            assertNotNull(operation)
            assertEquals(operationId, operation?.operationId)
            assertEquals(enqueuedWork?.id.toString(), operation?.workId)
            assertEquals(OperationState.QUEUED, operation?.state)
            assertEquals(ZipOperationScheduler.uniqueWorkName(operationId), enqueuedName)
            assertNotNull(enqueuedWork)
            assertEquals(request, repository.loadRequest(operationId))
        }

    @Test
    fun enqueueFailureMarksOperationFailed(): Unit =
        runBlocking {
            val scheduler =
                ZipOperationScheduler(repository) { _, _ ->
                    throw IllegalStateException("WorkManager is unavailable.")
                }

            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    scheduler.enqueueZip(ZipRequest(listOf("/source.txt"), "/destination.zip"), "destination.zip")
                }
            }

            val operation = repository.getOperation(TEST_OPERATION_ID)
            assertEquals(OperationState.FAILED, operation?.state)
            assertEquals("zip_enqueue_failed", operation?.failureCode)
        }

    @Test
    fun enqueueRunsThePersistedWorkRequest(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val operationRepository =
                OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val workManager = workManagerTestRule.workManager
            val scheduler =
                ZipOperationScheduler(operationRepository) { name, work ->
                    workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, work)
                }
            val directory = File(context.cacheDir, "zip-scheduler-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "source.txt").apply { writeText("scheduled content") }
            val output = File(directory, "output.zip")
            try {
                val operationId =
                    scheduler.enqueueZip(
                        ZipRequest(listOf(source.absolutePath), output.absolutePath),
                        output.name,
                    )

                val operation =
                    withTimeout(WORK_TIMEOUT_MILLIS) {
                        while (true) {
                            val current = operationRepository.getOperation(operationId)
                            if (current?.state?.isTerminal == true) return@withTimeout current
                            delay(WORK_POLL_MILLIS)
                        }
                        error("Unreachable")
                    }

                assertEquals(operationId, operation.operationId)
                assertNotNull(operation.workId)
                assertEquals(OperationState.SUCCEEDED, operation.state)
                assertTrue(output.isFile)
            } finally {
                directory.deleteRecursively()
            }
        }

    companion object {
        private const val WORK_TIMEOUT_MILLIS = 10_000L
        private const val WORK_POLL_MILLIS = 25L
        private const val TEST_OPERATION_ID = "c1b88442-5839-49d4-aede-4a2cefa3ac4e"
    }
}
