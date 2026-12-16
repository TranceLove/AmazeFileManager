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
import com.amaze.filemanager.database.CryptHandler
import com.amaze.filemanager.database.OperationRepository
import com.amaze.filemanager.database.models.explorer.EncryptedEntry
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.database.models.operations.OperationState
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import com.amaze.filemanager.filesystem.files.CryptUtil
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class CopyWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val repository =
        OperationRepository((context.applicationContext as AppConfig).operationDatabase)

    @Test
    fun copiesFileAndPersistsSuccess(): Unit =
        runBlocking {
            val directory = createTempDirectory()
            val source = File(directory, "source.txt").apply { writeText("worker copy content") }
            val target = File(directory, "target").apply { mkdirs() }
            try {
                val operationId =
                    repository.createOperation(copyRequest(source, target, move = false), source.name)

                val result = buildWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Success)
                assertEquals("worker copy content", File(target, source.name).readText())
                assertTrue(source.isFile)
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(operationId)?.state)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun movesFileAndPersistsMoveType(): Unit =
        runBlocking {
            val directory = createTempDirectory()
            val source = File(directory, "source.txt").apply { writeText("worker move content") }
            val target = File(directory, "target").apply { mkdirs() }
            try {
                val operationId =
                    repository.createOperation(copyRequest(source, target, move = true), source.name)

                val result = buildWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Success)
                assertFalse(source.exists())
                assertEquals("worker move content", File(target, source.name).readText())
                assertEquals(OperationState.SUCCEEDED, repository.getOperation(operationId)?.state)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun copiesEncryptedMetadataForFilesInsideDirectories(): Unit =
        runBlocking {
            val directory = createTempDirectory()
            val source = File(directory, "source").apply { mkdirs() }
            val nestedDirectory = File(source, "nested").apply { mkdirs() }
            val encryptedFile =
                File(nestedDirectory, "secret${CryptUtil.CRYPT_EXTENSION}")
                    .apply { writeText("encrypted content") }
            val target = File(directory, "target").apply { mkdirs() }
            val encryptedEntry = EncryptedEntry(encryptedFile.absolutePath, "test-password")
            val database = (context.applicationContext as AppConfig).explorerDatabase
            try {
                database.encryptedEntryDao().insert(encryptedEntry).blockingAwait()
                val operationId =
                    repository.createOperation(copyRequest(source, target, move = false), source.name)

                val result = buildWorker(operationId).doWork()

                assertTrue(result is ListenableWorker.Result.Success)
                val copiedEntry =
                    withTimeout(ENCRYPTED_ENTRY_TIMEOUT_MILLIS) {
                        while (true) {
                            CryptHandler.findEntry(File(target, "source/nested/${encryptedFile.name}").absolutePath)
                                ?.let { return@withTimeout it }
                            delay(ENCRYPTED_ENTRY_POLL_MILLIS)
                        }
                        error("Unreachable")
                    }
                assertEquals("test-password", copiedEntry.getPassword().value)
            } finally {
                database.encryptedEntryDao().delete(encryptedFile.absolutePath).blockingAwait()
                database.encryptedEntryDao()
                    .delete(File(target, "source/nested/${encryptedFile.name}").absolutePath)
                    .blockingAwait()
                directory.deleteRecursively()
            }
        }

    @Test
    fun missingSourcePersistsStructuredFailure(): Unit =
        runBlocking {
            val directory = createTempDirectory()
            val source = File(directory, "missing.txt")
            val target = File(directory, "target").apply { mkdirs() }
            try {
                val operationId =
                    repository.createOperation(copyRequest(source, target, move = false), source.name)

                val result = buildWorker(operationId).doWork()

                val operation = repository.getOperation(operationId)
                assertTrue(result is ListenableWorker.Result.Failure)
                assertEquals(OperationState.FAILED, operation?.state)
                assertTrue(operation?.failedItemsJson?.contains(source.absolutePath) == true)
            } finally {
                directory.deleteRecursively()
            }
        }

    private suspend fun buildWorker(operationId: String): CopyWorker {
        val worker =
            TestListenableWorkerBuilder<CopyWorker>(context)
                .setInputData(workDataOf(CopyWorker.INPUT_OPERATION_ID to operationId))
                .build()
        assertTrue(repository.attachWorkId(operationId, worker.id.toString()))
        return worker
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

    private fun createTempDirectory(): File =
        File(context.cacheDir, "copy-worker-${System.nanoTime()}").apply {
            check(mkdirs()) { "Unable to create copy worker test directory." }
        }

    companion object {
        private const val ENCRYPTED_ENTRY_TIMEOUT_MILLIS = 5_000L
        private const val ENCRYPTED_ENTRY_POLL_MILLIS = 25L
    }
}
