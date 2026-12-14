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
import com.amaze.filemanager.database.models.operations.ConflictSetting
import com.amaze.filemanager.database.models.operations.CopyRequest
import com.amaze.filemanager.database.models.operations.OperationSource
import com.amaze.filemanager.fileoperations.filesystem.OpenMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [android.os.Build.VERSION_CODES.P])
class CopyOperationRunnerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun copiesFileAndReportsCompletion() =
        runBlocking {
            val directory = createTempDirectory()
            try {
                val source = File(directory, "source.txt").apply { writeText("copied contents") }
                val target = File(directory, "target").apply { mkdirs() }
                val progress = mutableListOf<OperationProgress>()
                val result =
                    CopyOperationRunner(
                        context,
                        RecordingProgressReporter(progress),
                        cancellationChecker { false },
                    ).run(copyRequest(source, target, move = false))

                assertEquals(emptyList<String>(), result.failedSourcePaths)
                assertEquals(source.readText(), File(target, source.name).readText())
                assertTrue(source.exists())
                assertEquals(1L, progress.last().itemsCompleted)
                assertEquals(15L, progress.last().bytesCompleted)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun failedTargetWriteDoesNotDeleteMoveSource() =
        runBlocking {
            val directory = createTempDirectory()
            try {
                val source = File(directory, "source.txt").apply { writeText("contents") }
                val target = File(directory, "target").apply { mkdirs() }
                val result =
                    CopyOperationRunner(
                        context,
                        RecordingProgressReporter(mutableListOf()),
                        cancellationChecker { false },
                        enableFastMoveOptimization = false,
                        copyFile = { _, _, _, _ -> throw IOException("Target write failed.") },
                    ).run(copyRequest(source, target, move = true))

                assertEquals(listOf(source.absolutePath), result.failedSourcePaths)
                assertTrue(source.exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun cancellationBeforeMoveCleanupPreservesSource() =
        runBlocking {
            val directory = createTempDirectory()
            val cancellationRequested = AtomicBoolean(false)
            try {
                val source = File(directory, "source.bin")
                source.writeBytes(ByteArray(8 * 1024 * 1024) { it.toByte() })
                val target = File(directory, "target").apply { mkdirs() }
                val reporter =
                    object : OperationProgressReporter {
                        override suspend fun report(
                            progress: OperationProgress,
                            finalUpdate: Boolean,
                        ) {
                            if (progress.bytesCompleted > 0) cancellationRequested.set(true)
                        }

                        override suspend fun markStalled() = Unit

                        override suspend fun markResumed() = Unit

                        override fun stopMonitoring() = Unit
                    }

                var wasCancelled = false
                try {
                    CopyOperationRunner(
                        context,
                        reporter,
                        cancellationChecker { cancellationRequested.get() },
                        cancellationPollMillis = 1,
                        enableFastMoveOptimization = false,
                    ).run(copyRequest(source, target, move = true))
                } catch (exception: CancellationException) {
                    wasCancelled = true
                }

                assertTrue(wasCancelled)
                assertTrue(source.exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun sameFilesystemMoveUsesRenameAndRemovesSource() =
        runBlocking {
            val directory = createTempDirectory()
            try {
                val source = File(directory, "source.txt").apply { writeText("move contents") }
                val target = File(directory, "target").apply { mkdirs() }
                var copied = false
                val result =
                    CopyOperationRunner(
                        context,
                        RecordingProgressReporter(mutableListOf()),
                        cancellationChecker { false },
                        copyFile = { _, _, _, _ -> copied = true },
                    ).run(copyRequest(source, target, move = true))

                assertEquals(emptyList<String>(), result.failedSourcePaths)
                assertFalse(source.exists())
                assertEquals("move contents", File(target, source.name).readText())
                assertFalse(copied)
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun rejectsCopyIntoSourceDescendantWithoutCreatingTarget() =
        runBlocking {
            val directory = createTempDirectory()
            try {
                val source =
                    File(directory, "source").apply {
                        mkdirs()
                        File(this, "nested.txt").writeText("contents")
                    }
                val descendant = File(source, "nested")
                val result =
                    CopyOperationRunner(
                        context,
                        RecordingProgressReporter(mutableListOf()),
                        cancellationChecker { false },
                    ).run(copyRequest(source, descendant, move = false))

                assertEquals(listOf(source.absolutePath), result.failedSourcePaths)
                assertTrue(source.isDirectory)
                assertFalse(File(descendant, source.name).exists())
            } finally {
                directory.deleteRecursively()
            }
        }

    @Test
    fun directoryMoveCopiesContentsBeforeRemovingSource() =
        runBlocking {
            val directory = createTempDirectory()
            try {
                val source =
                    File(directory, "source").apply {
                        mkdirs()
                        File(this, "nested").mkdir()
                        File(this, "nested/file.txt").writeText("nested contents")
                    }
                val target = File(directory, "target").apply { mkdirs() }

                val result =
                    CopyOperationRunner(
                        context,
                        RecordingProgressReporter(mutableListOf()),
                        cancellationChecker { false },
                    ).run(copyRequest(source, target, move = true))

                assertEquals(emptyList<String>(), result.failedSourcePaths)
                assertFalse(source.exists())
                assertEquals("nested contents", File(target, "source/nested/file.txt").readText())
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

    private fun createTempDirectory(): File =
        File(context.cacheDir, "copy-runner-${System.nanoTime()}").apply {
            check(mkdirs()) { "Unable to create copy test directory." }
        }

    private fun cancellationChecker(isRequested: () -> Boolean): OperationCancellationChecker =
        object : OperationCancellationChecker {
            override suspend fun isCancellationRequested(): Boolean = isRequested()

            override suspend fun throwIfCancellationRequested() {
                if (isCancellationRequested()) {
                    throw CancellationException("Test cancellation requested.")
                }
            }
        }

    private class RecordingProgressReporter(
        private val progress: MutableList<OperationProgress>,
    ) : OperationProgressReporter {
        override suspend fun report(
            progress: OperationProgress,
            finalUpdate: Boolean,
        ) {
            this.progress += progress
        }

        override suspend fun markStalled() = Unit

        override suspend fun markResumed() = Unit

        override fun stopMonitoring() = Unit
    }
}
