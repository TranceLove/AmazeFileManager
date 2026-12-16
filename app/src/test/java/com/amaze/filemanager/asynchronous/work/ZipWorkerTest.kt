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
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.database.models.operations.ZipRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class ZipWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val repository =
        OperationRepository((context.applicationContext as AppConfig).operationDatabase)

    @Test
    fun createsArchiveAndPersistsSuccess(): Unit =
        runBlocking {
            val directory = File(context.cacheDir, "zip-worker-success-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "source.txt").apply { writeText("worker archive content") }
            val sourceModifiedAt = 1_600_000_000_000L
            assertTrue(source.setLastModified(sourceModifiedAt))
            val output = File(directory, "output.zip")
            try {
                val operationId =
                    repository.createOperation(
                        ZipRequest(listOf(source.absolutePath), output.absolutePath),
                        output.name,
                    )

                val result = buildWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Success)
                assertTrue(output.isFile)
                ZipFile(output).use { archive ->
                    val entry = archive.getEntry("source.txt")
                    assertEquals(
                        "worker archive content",
                        archive.getInputStream(entry)
                            .bufferedReader()
                            .use { it.readText() },
                    )
                    assertEquals(sourceModifiedAt, entry.lastModifiedTime.toMillis())
                }
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(operationId)?.state)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun sourceFailurePersistsFailureAndRemovesPartialArchive(): Unit =
        runBlocking {
            val directory = File(context.cacheDir, "zip-worker-failure-${System.nanoTime()}").apply { mkdirs() }
            val output = File(directory, "output.zip")
            val missingSource = File(directory, "missing.txt")
            try {
                val operationId =
                    repository.createOperation(
                        ZipRequest(listOf(missingSource.absolutePath), output.absolutePath),
                        output.name,
                    )

                val result = buildWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Failure)
                assertFalse(output.exists())
                assertEquals(OperationState.FAILED, repository.getOperation(operationId)?.state)
                assertEquals("zip_failed", repository.getOperation(operationId)?.failureCode)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun queuedCancellationPersistsCancelledState(): Unit =
        runBlocking {
            val directory = File(context.cacheDir, "zip-worker-cancel-${System.nanoTime()}").apply { mkdirs() }
            val source = File(directory, "source.txt").apply { writeText("cancelled content") }
            val output = File(directory, "output.zip")
            try {
                val operationId =
                    repository.createOperation(
                        ZipRequest(listOf(source.absolutePath), output.absolutePath),
                        output.name,
                    )
                val worker = buildWorker(operationId)
                assertTrue(repository.requestCancellation(operationId))

                val result = worker.doWork()

                assertTrue(result is ListenableWorker.Result.Failure)
                assertEquals(OperationState.CANCELLED, repository.getOperation(operationId)?.state)
                assertFalse(output.exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    private suspend fun buildWorker(operationId: String): ZipWorker {
        val worker =
            TestListenableWorkerBuilder<ZipWorker>(context)
                .setInputData(workDataOf(ZipWorker.INPUT_OPERATION_ID to operationId))
                .build()
        assertTrue(repository.attachWorkId(operationId, worker.id.toString()))
        return worker
    }
}
