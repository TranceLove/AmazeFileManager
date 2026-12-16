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

import com.amaze.filemanager.application.AppConfig
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class CopyOperationSchedulerTest {
    @get:Rule
    val workManagerTestRule = WorkManagerTestRule()

    @Test
    fun enqueuePersistsMoveRequestAndAssociatedWork(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            var enqueuedWork = false
            val scheduler =
                CopyOperationScheduler(repository) { _, _ ->
                    enqueuedWork = true
                }
            val source =
                File(context.cacheDir, "copy-scheduler-${System.nanoTime()}.txt").apply {
                    writeText("copy")
                }
            val request = copyRequest(source, File(context.cacheDir, "target"), move = true)

            val operationId = scheduler.enqueueCopy(request, source.name)
            val operation = repository.getOperation(operationId)

            assertTrue(enqueuedWork)
            assertEquals(OperationState.QUEUED, operation?.state)
            assertEquals(request.type, operation?.type)
            assertNotNull(operation?.workId)
            assertEquals(request, repository.loadRequest(operationId))
            source.delete()
        }

    @Test
    fun enqueueFailureMarksCopyOperationFailed(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            var operationId: String? = null
            val scheduler =
                CopyOperationScheduler(repository) { _, work ->
                    operationId = work.workSpec.input.getString(CopyWorker.INPUT_OPERATION_ID)
                    throw IllegalStateException("enqueue failed")
                }
            val source = File(context.cacheDir, "copy-source.txt")

            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    scheduler.enqueueCopy(copyRequest(source, File(context.cacheDir, "target"), move = false), source.name)
                }
            }

            val operation = repository.getOperation(requireNotNull(operationId))
            assertEquals(OperationState.FAILED, operation?.state)
            assertEquals("copy_enqueue_failed", operation?.failureCode)
        }

    @Test
    fun enqueueRunsCopyWorker(): Unit =
        runBlocking {
            val context = workManagerTestRule.context
            val repository = OperationRepository((context.applicationContext as AppConfig).operationDatabase)
            val scheduler =
                CopyOperationScheduler(repository) { name, work ->
                    workManagerTestRule.workManager.enqueueOperation(name, work)
                }
            val directory =
                File(context.cacheDir, "copy-scheduler-run-${System.nanoTime()}").apply {
                    mkdirs()
                }
            val source = File(directory, "source.txt").apply { writeText("scheduled copy") }
            val target = File(directory, "target").apply { mkdirs() }
            try {
                val operationId =
                    scheduler.enqueueCopy(
                        copyRequest(source, target, move = false),
                        source.name,
                    )

                val operation =
                    withTimeout(WORK_TIMEOUT_MILLIS) {
                        while (true) {
                            val current = repository.getOperation(operationId)
                            if (current?.state?.isTerminal == true) return@withTimeout current
                            delay(WORK_POLL_MILLIS)
                        }
                        error("Unreachable")
                    }

                assertEquals(OperationState.SUCCEEDED, operation.state)
                assertEquals("scheduled copy", File(target, source.name).readText())
                assertTrue(source.isFile)
            } finally {
                directory.deleteRecursively()
            }
        }

    private fun copyRequest(
        source: File,
        target: File,
        move: Boolean,
    ) = CopyRequest(
        sourcePaths = listOf(source.absolutePath),
        targetPath = target.absolutePath,
        move = move,
        openMode = OpenMode.FILE,
        rootExplorer = false,
        conflictSetting = ConflictSetting.OVERWRITE,
        sources =
            listOf(
                OperationSource(
                    path = source.absolutePath,
                    openMode = OpenMode.FILE,
                    name = source.name,
                    size = source.length(),
                    lastModified = source.lastModified(),
                    isDirectory = source.isDirectory,
                ),
            ),
    )

    companion object {
        private const val WORK_TIMEOUT_MILLIS = 10_000L
        private const val WORK_POLL_MILLIS = 25L
    }
}
